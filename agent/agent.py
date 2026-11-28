"""RemotePC agent -- runs on the Windows machine being controlled.

Connects out to the relay (so no port forwarding and no inbound firewall rule),
joins the room derived from the pairing key, and streams tile deltas to whoever
holds that key. All payloads are encrypted before they leave this process.

Flow control is stop-and-wait with a small window: the agent will not capture
a new frame until the viewer has acked all but one of the frames in flight.
Delta tiles are only correct if every frame arrives, so letting the agent run
ahead of a slow phone would desynchronise the image permanently rather than
merely dropping quality.
"""
import argparse
import json
import os
import socket
import sys
import threading
import time
import traceback
import urllib.request

import websocket

import protocol as P
import winput
from capture import ScreenCapture

CONFIG_DIR = os.path.join(os.environ.get("APPDATA") or os.path.expanduser("~"), "RemotePC")
CONFIG_PATH = os.path.join(CONFIG_DIR, "config.json")

# Flow control. A delta frame is only correct if every earlier frame arrived,
# so the viewer acks each one and we cap how many are unacked. A fixed window
# of 2 caps throughput at 2/RTT: over a 500 ms path that is 4 fps no matter how
# fast the link is. The window is therefore sized from the measured ack RTT
# (enough frames to keep the pipe full) with a byte cap against bufferbloat.
MIN_WINDOW = 2
MAX_WINDOW = 10
MAX_BYTES_IN_FLIGHT = 600_000
ACK_TIMEOUT = 6.0          # a viewer this far behind is treated as stalled
IDLE_POLL = 0.25
KEEPALIVE_SECS = 540       # Render free tier sleeps an idle web service


LOG_PATH = os.path.join(CONFIG_DIR, "agent.log")
_log_lock = threading.Lock()


_singleton_handle = None


def acquire_single_instance():
    """Return False if another agent already owns this user session.

    Two agents on one PC are not merely redundant: each one joining the relay
    evicts the other, the evicted one reconnects and evicts it back, and the
    session flaps forever. The common way to end up with two is an autostart
    task plus a manual launch, so guard against it rather than document it.
    """
    global _singleton_handle
    import ctypes
    ERROR_ALREADY_EXISTS = 183
    k32 = ctypes.WinDLL("kernel32", use_last_error=True)
    k32.CreateMutexW.restype = ctypes.c_void_p
    handle = k32.CreateMutexW(None, False, "RemotePCAgentSingleton")
    if not handle:
        return True                                  # cannot tell; do not block
    if ctypes.get_last_error() == ERROR_ALREADY_EXISTS:
        return False
    _singleton_handle = handle                       # must outlive this call
    return True


def log(*a):
    line = time.strftime("[%Y-%m-%d %H:%M:%S] ") + " ".join(str(x) for x in a)
    print(line, flush=True)
    # When started by the logon task there is no console to read, so the log
    # file is the only way to find out why a session is not connecting.
    try:
        with _log_lock:
            os.makedirs(CONFIG_DIR, exist_ok=True)
            if os.path.exists(LOG_PATH) and os.path.getsize(LOG_PATH) > 2_000_000:
                os.replace(LOG_PATH, LOG_PATH + ".1")
            with open(LOG_PATH, "a", encoding="utf-8") as f:
                f.write(line + "\n")
    except Exception:
        pass


# ------------------------------------------------------------------ config --

def load_config():
    os.makedirs(CONFIG_DIR, exist_ok=True)
    cfg = {}
    if os.path.exists(CONFIG_PATH):
        try:
            with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                cfg = json.load(f)
        except Exception:
            log("config unreadable, starting fresh")
            cfg = {}
    changed = False
    if not cfg.get("key"):
        cfg["key"] = P.key_to_string(P.generate_key())
        changed = True
    cfg.setdefault("server", "")
    cfg.setdefault("monitor", 1)
    cfg.setdefault("quality", 55)
    cfg.setdefault("max_width", 1280)
    cfg.setdefault("max_fps", 20)
    if changed:
        save_config(cfg)
    return cfg


def save_config(cfg):
    os.makedirs(CONFIG_DIR, exist_ok=True)
    tmp = CONFIG_PATH + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(cfg, f, indent=2)
    os.replace(tmp, CONFIG_PATH)


def ws_url(server):
    s = server.strip().rstrip("/")
    if s.startswith("http://"):
        s = "ws://" + s[7:]
    elif s.startswith("https://"):
        s = "wss://" + s[8:]
    elif not s.startswith("ws://") and not s.startswith("wss://"):
        s = "wss://" + s
    return s


def http_url(server):
    s = ws_url(server)
    return ("https://" + s[6:]) if s.startswith("wss://") else ("http://" + s[5:])


# ------------------------------------------------------------------- agent --

class Agent:
    def __init__(self, cfg):
        self.cfg = cfg
        self.key = P.key_from_string(cfg["key"])
        self.room = P.room_id(self.key)
        self.crypto = P.Crypto(self.key)
        self.cap = ScreenCapture(cfg["monitor"], cfg["max_width"], cfg["quality"])

        self.ws = None
        self.connected = threading.Event()
        self.viewers = 0
        self.stop = threading.Event()

        self.lock = threading.Condition()
        self.seq = 0
        self.last_ack = 0
        self.sent = {}               # seq -> (send time, bytes), for RTT + byte cap
        self.rtt = 0.3               # smoothed ack round-trip, seconds
        self.window = 4
        self.force_key = True
        self.last_ack_time = time.time()

        self.max_fps = max(1, min(30, int(cfg.get("max_fps", 20))))
        self._stream_thread = None
        self.replaced = False
        self._last_cursor = (-2, -2)
        self._stat_frames = 0
        self._stat_t = time.time()

    # -- send helpers -----------------------------------------------------
    def send_enc(self, plaintext):
        ws = self.ws
        if ws is None:
            return False
        try:
            ws.send(self.crypto.encrypt(plaintext), opcode=websocket.ABNF.OPCODE_BINARY)
            return True
        except Exception:
            return False

    def send_json(self, obj):
        ws = self.ws
        if ws is None:
            return
        try:
            ws.send(json.dumps(obj))
        except Exception:
            pass

    # -- websocket callbacks ----------------------------------------------
    def on_open(self, ws):
        log("connected; joining room", self.room[:8] + "...")
        self.ws = ws
        self.send_json({"t": "join", "role": "agent", "room": self.room})
        self.connected.set()

    def on_message(self, ws, message):
        if isinstance(message, str):
            self._on_control(message)
            return
        try:
            plaintext = self.crypto.decrypt(message)
        except Exception:
            # Wrong key, or someone probing the room. Never fatal.
            log("dropped an undecryptable frame (wrong pairing key?)")
            return
        try:
            t, payload = P.decode(plaintext)
        except Exception as e:
            log("bad message:", e)
            return

        if t == P.MSG_ACK:
            with self.lock:
                now = time.time()
                if payload > self.last_ack:
                    self.last_ack = payload
                    entry = self.sent.get(payload)
                    if entry:
                        sample = now - entry[0]
                        self.rtt = 0.8 * self.rtt + 0.2 * sample
                        self.window = max(MIN_WINDOW, min(MAX_WINDOW,
                                          int(self.rtt * self.max_fps) + 2))
                    for k in [k for k in self.sent if k <= payload]:
                        del self.sent[k]
                self.last_ack_time = now
                self.lock.notify_all()
        elif t == P.MSG_REFRESH:
            with self.lock:
                self.force_key = True
                self.lock.notify_all()
        elif t == P.MSG_QUALITY:
            self.cap.set_quality(payload.get("quality"), payload.get("max_width"))
            fps = payload.get("max_fps") or 0
            if fps:
                self.max_fps = max(1, min(30, int(fps)))
            with self.lock:
                self.force_key = True
                self.lock.notify_all()
            log("quality ->", self.cap.quality, "width", self.cap.max_width, "fps", self.max_fps)
        elif t == P.MSG_INPUT:
            self._apply_input(payload)

    def _on_control(self, raw):
        try:
            msg = json.loads(raw)
        except Exception:
            return
        t = msg.get("t")
        if t == "joined":
            log("joined relay as agent")
        elif t == "viewer_joined":
            self.viewers = msg.get("viewers", 1)
            log("viewer connected (%d total)" % self.viewers)
            self._send_info()
            with self.lock:
                self.force_key = True
                self.last_ack = self.seq      # a new viewer must not inherit old backlog
                self.sent.clear()
                self._last_cursor = (-2, -2)
                self.last_ack_time = time.time()
                self.lock.notify_all()
        elif t == "viewer_left":
            self.viewers = msg.get("viewers", 0)
            log("viewer disconnected (%d left)" % self.viewers)
        elif t == "replaced":
            # Another agent joined this room. Retrying would start an eviction
            # war, so stand down and let the newer instance serve.
            log("another agent took over this room; exiting")
            self.replaced = True
        elif t == "error":
            log("relay error:", msg.get("msg"))

    def _send_info(self):
        mons = []
        for i, m in enumerate(self.cap.monitor_list()):
            mons.append({"i": i, "w": m["width"], "h": m["height"]})
        self.send_enc(P.encode_info(json.dumps({
            "host": socket.gethostname(),
            "monitors": mons,
            "active": self.cap.monitor_index,
            "quality": self.cap.quality,
            "maxWidth": self.cap.max_width,
        })))

    # -- input ------------------------------------------------------------
    def _apply_input(self, ev):
        try:
            k = ev["k"]
            if k == "move":
                winput.move_abs(*self.cap.image_to_screen(ev["x"], ev["y"]))
            elif k == "down":
                if ev["x"] >= 0:
                    winput.move_abs(*self.cap.image_to_screen(ev["x"], ev["y"]))
                winput.button(True, ev["button"])
            elif k == "up":
                if ev["x"] >= 0:
                    winput.move_abs(*self.cap.image_to_screen(ev["x"], ev["y"]))
                winput.button(False, ev["button"])
            elif k == "scroll":
                winput.scroll(ev["dy"], ev["dx"])
            elif k == "key":
                winput.key(ev["vk"], ev["down"])
            elif k == "text":
                winput.type_text(ev["text"])
            elif k == "combo":
                winput.combo(ev["vks"])
        except Exception as e:
            log("input failed:", e)

    # -- streaming --------------------------------------------------------
    def _stream_loop(self):
        while not self.stop.is_set():
            # The thread is started before the socket finishes opening, so wait
            # for the connection rather than treating "not yet open" as "done".
            if not self.connected.is_set():
                time.sleep(0.05)
                continue
            if self.viewers <= 0:
                # Nothing to send to: do not burn CPU or Render bandwidth.
                time.sleep(IDLE_POLL)
                continue

            with self.lock:
                while ((self.seq - self.last_ack) >= self.window
                       or (self.sent and sum(b for _, b in self.sent.values()) >= MAX_BYTES_IN_FLIGHT)
                       ) and not self.stop.is_set():
                    if not self.connected.is_set() or self.viewers <= 0:
                        break
                    self.lock.wait(0.25)
                    if time.time() - self.last_ack_time > ACK_TIMEOUT:
                        # Viewer stalled. Resync rather than block forever.
                        log("viewer stalled; resyncing")
                        self.last_ack = self.seq
                        self.sent.clear()
                        self.force_key = True
                        self.last_ack_time = time.time()
                        break
                force_key = self.force_key
                self.force_key = False

            if self.stop.is_set() or not self.connected.is_set() or self.viewers <= 0:
                continue

            min_interval = 1.0 / self.max_fps
            t0 = time.perf_counter()
            try:
                tiles, w, h, keyframe, arr = self.cap.next_frame(force_key)
            except Exception as e:
                log("capture failed:", e)
                self.cap.invalidate()
                time.sleep(0.5)
                continue

            try:
                cur = self.cap.screen_to_image(*winput.cursor_pos())
            except Exception:
                cur = (-1, -1)

            # mss does not capture the pointer, so moving the mouse over a
            # static screen changes no tiles at all. Skipping those frames
            # would freeze the cursor drawn on the phone, so a cursor move is
            # itself a reason to send -- a zero-tile frame is valid and cheap.
            if not tiles and not keyframe and cur == self._last_cursor:
                time.sleep(0.03)          # nothing moved; poll gently
                continue

            with self.lock:
                self.seq += 1
                seq = self.seq
            payload = P.encode_frame(seq, keyframe, w, h, cur, tiles)
            # Registered BEFORE the send: an ack can beat us back here, and a
            # late registration would leave an entry nothing ever clears.
            with self.lock:
                self.sent[seq] = (time.time(), len(payload))
            if not self.send_enc(payload):
                with self.lock:
                    self.sent.pop(seq, None)
                    self.seq -= 1
                self.cap.invalidate()
                time.sleep(0.2)
                continue
            self.cap.commit(arr)
            self._last_cursor = cur

            # One line every 10 s while streaming: tells you whether lag is the
            # network (high rtt) or the PC (low fps with low rtt).
            self._stat_frames += 1
            now = time.time()
            if now - self._stat_t >= 10:
                log("stats: %.1f fps, ack rtt %d ms, window %d" % (
                    self._stat_frames / (now - self._stat_t), self.rtt * 1000, self.window))
                self._stat_frames, self._stat_t = 0, now

            dt = time.perf_counter() - t0
            if dt < min_interval:
                time.sleep(min_interval - dt)

    def start_stream(self):
        self.stop.clear()
        self._stream_thread = threading.Thread(target=self._stream_loop, daemon=True, name="stream")
        self._stream_thread.start()

    def stop_stream(self):
        self.stop.set()
        with self.lock:
            self.lock.notify_all()
        t = self._stream_thread
        if t and t.is_alive():
            t.join(timeout=2.0)
        self._stream_thread = None

    def on_close(self, ws, code, msg):
        log("disconnected (%s %s)" % (code, msg))
        self.connected.clear()
        self.viewers = 0
        self.ws = None
        self.cap.invalidate()

    def on_error(self, ws, err):
        log("socket error:", err)


# -------------------------------------------------------------- keepalive --

def keepalive_thread(server, stop_evt):
    """Render free web services sleep after ~15 min without HTTP traffic.

    Websocket frames may or may not reset that timer depending on how the edge
    proxy accounts for them, so we make a cheap, explicit HTTP request instead
    of relying on it.
    """
    url = http_url(server) + "/health"
    while not stop_evt.wait(KEEPALIVE_SECS):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "remotepc-agent"})
            urllib.request.urlopen(req, timeout=20).read()
        except Exception:
            pass


# ------------------------------------------------------------------- main --

def run(cfg):
    if not acquire_single_instance():
        log("another RemotePC agent is already running on this PC; exiting")
        return
    winput.setup_process()
    winput.inhibit_sleep()

    agent = Agent(cfg)
    url = ws_url(cfg["server"])

    log("relay:", url)
    log("room :", agent.room)
    log("pairing key:", P.format_key_for_display(cfg["key"]))
    log("waiting for a phone to connect...")

    stop_evt = threading.Event()
    threading.Thread(target=keepalive_thread, args=(cfg["server"], stop_evt), daemon=True).start()

    backoff = 1.0
    try:
        while True:
            app = websocket.WebSocketApp(
                url,
                on_open=agent.on_open,
                on_message=agent.on_message,
                on_close=agent.on_close,
                on_error=agent.on_error,
            )
            started = time.time()
            agent.start_stream()
            try:
                app.run_forever(ping_interval=25, ping_timeout=10)
            except KeyboardInterrupt:
                raise
            except Exception as e:
                log("run_forever ended:", e)
            agent.stop_stream()
            agent.connected.clear()

            if agent.replaced:
                log("stopping: this room is served by another agent")
                break

            # A connection that stayed up a while was healthy, so a later drop
            # is a blip, not a misconfiguration: start over from a short delay.
            backoff = 1.0 if (time.time() - started) > 60 else min(max(backoff * 2, 1.0), 30.0)
            log("reconnecting in %.0fs" % backoff)
            time.sleep(backoff)
    except KeyboardInterrupt:
        log("shutting down")
    finally:
        stop_evt.set()
        agent.stop_stream()
        agent.cap.close()
        winput.release_sleep()


def main():
    ap = argparse.ArgumentParser(description="RemotePC agent")
    ap.add_argument("--server", help="relay URL, e.g. wss://remotepc-relay.onrender.com")
    ap.add_argument("--monitor", type=int, help="monitor index (1 = primary)")
    ap.add_argument("--quality", type=int, help="JPEG quality 20-95")
    ap.add_argument("--max-width", type=int, help="downscale width, e.g. 1280")
    ap.add_argument("--fps", type=int, help="max frames per second")
    ap.add_argument("--show-key", action="store_true", help="print the pairing key and exit")
    ap.add_argument("--reset-key", action="store_true", help="generate a new pairing key")
    args = ap.parse_args()

    cfg = load_config()
    if args.reset_key:
        cfg["key"] = P.key_to_string(P.generate_key())
    if args.server:
        cfg["server"] = args.server
    if args.monitor is not None:
        cfg["monitor"] = args.monitor
    if args.quality:
        cfg["quality"] = args.quality
    if args.max_width:
        cfg["max_width"] = args.max_width
    if args.fps:
        cfg["max_fps"] = args.fps
    save_config(cfg)

    if args.show_key or args.reset_key:
        print()
        print("  Pairing key : " + P.format_key_for_display(cfg["key"]))
        print("  Room id     : " + P.room_id(P.key_from_string(cfg["key"])))
        print("  Server      : " + (cfg["server"] or "(not set)"))
        print()
        print("  Enter the pairing key and server URL in the Android app.")
        print("  Anyone holding this key can control this PC. Do not share it.")
        print()
        return

    if not cfg["server"]:
        print("No relay URL configured.\n")
        print("  python agent.py --server wss://YOUR-APP.onrender.com\n")
        sys.exit(2)

    try:
        run(cfg)
    except Exception:
        traceback.print_exc()
        sys.exit(1)


if __name__ == "__main__":
    main()
