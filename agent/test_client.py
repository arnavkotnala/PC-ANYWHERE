"""End-to-end test client: speaks exactly the protocol the Android app speaks.

Its job is to prove, without a phone, that:
  * the relay routes agent <-> viewer traffic,
  * frames decrypt with the pairing key,
  * tiles reassemble into a correct image (written out as a PNG to eyeball),
  * delta frames keep the image in sync over time,
  * injected input actually moves the real cursor, and the coordinate mapping
    round-trips (we ask for image coords X,Y and check the agent reports the
    cursor back at X,Y in a later frame).

Deliberately does NOT send keystrokes: this runs against the live desktop.
"""
import io
import json
import os
import sys
import threading
import time

from PIL import Image
import websocket

import protocol as P

OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "_testout")


class TestClient:
    def __init__(self, url, key_str):
        self.key = P.key_from_string(key_str)
        self.room = P.room_id(self.key)
        self.crypto = P.Crypto(self.key)
        self.url = url
        self.ws = None

        self.canvas = None
        self.img_w = self.img_h = 0
        self.frames = 0
        self.keyframes = 0
        self.delta_frames = 0
        self.tiles_total = 0
        self.bytes_total = 0
        self.cursor = (-1, -1)
        self.info = None
        self.errors = []
        self.first_frame = threading.Event()
        self.done = threading.Event()

    def on_open(self, ws):
        self.ws = ws
        ws.send(json.dumps({"t": "join", "role": "viewer", "room": self.room}))

    def on_message(self, ws, message):
        if isinstance(message, str):
            print("   [control]", message.strip())
            return
        self.bytes_total += len(message)
        try:
            plain = self.crypto.decrypt(message)
        except Exception as e:
            self.errors.append("decrypt failed: %s" % e)
            return
        try:
            t, d = P.decode(plain)
        except Exception as e:
            self.errors.append("decode failed: %s" % e)
            return

        if t == P.MSG_INFO:
            self.info = json.loads(d)
            print("   [info]", d)
            return
        if t != P.MSG_FRAME:
            return

        if self.canvas is None or (d["w"], d["h"]) != (self.img_w, self.img_h):
            if not d["keyframe"]:
                self.errors.append("first frame was not a keyframe")
            self.img_w, self.img_h = d["w"], d["h"]
            self.canvas = Image.new("RGB", (self.img_w, self.img_h), (0, 0, 0))

        for (tx, ty, tw, th, jpg) in d["tiles"]:
            try:
                tile = Image.open(io.BytesIO(jpg))
                tile.load()
            except Exception as e:
                self.errors.append("tile decode failed at %d,%d: %s" % (tx, ty, e))
                continue
            if tile.size != (tw, th):
                self.errors.append("tile size mismatch: hdr %dx%d jpeg %dx%d"
                                   % (tw, th, tile.size[0], tile.size[1]))
            self.canvas.paste(tile, (tx, ty))

        self.frames += 1
        self.tiles_total += len(d["tiles"])
        if d["keyframe"]:
            self.keyframes += 1
        else:
            self.delta_frames += 1
        self.cursor = d["cursor"]

        # Ack exactly as the app does -- the agent will not advance without it.
        self.send(P.encode_ack(d["seq"]))
        self.first_frame.set()

    def send(self, plaintext):
        try:
            self.ws.send(self.crypto.encrypt(plaintext), opcode=websocket.ABNF.OPCODE_BINARY)
        except Exception as e:
            self.errors.append("send failed: %s" % e)

    def on_error(self, ws, e):
        self.errors.append("ws error: %s" % e)

    def on_close(self, ws, c, m):
        self.done.set()

    def run_async(self):
        app = websocket.WebSocketApp(self.url, on_open=self.on_open, on_message=self.on_message,
                                     on_error=self.on_error, on_close=self.on_close)
        self.app = app
        threading.Thread(target=lambda: app.run_forever(ping_interval=25), daemon=True).start()


def main():
    url = sys.argv[1] if len(sys.argv) > 1 else "ws://localhost:10000"
    key = sys.argv[2]
    os.makedirs(OUT_DIR, exist_ok=True)

    c = TestClient(url, key)
    print("1) connecting to", url, "room", c.room[:12] + "...")
    c.run_async()

    if not c.first_frame.wait(30):
        print("FAIL: no frame within 30s"); print("errors:", c.errors); sys.exit(1)
    print("2) first frame received: %dx%d" % (c.img_w, c.img_h))

    # Let a few seconds of delta frames flow so the diff path is exercised.
    time.sleep(4)
    p1 = os.path.join(OUT_DIR, "screen_1.png")
    c.canvas.save(p1)
    print("3) after 4s: %d frames (%d key, %d delta), %d tiles, %.1f KB"
          % (c.frames, c.keyframes, c.delta_frames, c.tiles_total, c.bytes_total / 1024.0))
    print("   wrote", p1)

    # -- input round trip --------------------------------------------------
    target = (int(c.img_w * 0.25), int(c.img_h * 0.25))
    print("4) sending mouse move to image coords", target)
    before = c.cursor
    c.send(P.encode_input_move(*target))

    ok = False
    for _ in range(60):
        time.sleep(0.1)
        cx, cy = c.cursor
        if abs(cx - target[0]) <= 3 and abs(cy - target[1]) <= 3:
            ok = True
            break
    print("   cursor was %s, now %s -> %s" % (before, c.cursor, "MATCH" if ok else "MISMATCH"))

    # Second point, to rule out a coincidence.
    ok2 = False
    target2 = (int(c.img_w * 0.70), int(c.img_h * 0.60))
    c.send(P.encode_input_move(*target2))
    for _ in range(60):
        time.sleep(0.1)
        cx, cy = c.cursor
        if abs(cx - target2[0]) <= 3 and abs(cy - target2[1]) <= 3:
            ok2 = True
            break
    print("   second move to %s -> %s" % (target2, "MATCH" if ok2 else "MISMATCH"))

    # -- refresh / keyframe on demand --------------------------------------
    k_before = c.keyframes
    c.send(P.encode_refresh())
    time.sleep(2)
    refreshed = c.keyframes > k_before
    print("5) refresh requested -> keyframe %s" % ("received" if refreshed else "NOT received"))

    time.sleep(2)
    p2 = os.path.join(OUT_DIR, "screen_2.png")
    c.canvas.save(p2)
    print("6) wrote", p2)
    print("   totals: %d frames, %.1f KB, avg %.1f KB/frame"
          % (c.frames, c.bytes_total / 1024.0, c.bytes_total / 1024.0 / max(1, c.frames)))

    try:
        c.app.close()
    except Exception:
        pass

    print()
    if c.errors:
        print("ERRORS:")
        for e in c.errors[:20]:
            print("  -", e)
    passed = (c.frames > 5 and c.delta_frames > 0 and ok and ok2 and refreshed and not c.errors)
    print("RESULT:", "PASS" if passed else "FAIL")
    sys.exit(0 if passed else 1)


if __name__ == "__main__":
    main()
