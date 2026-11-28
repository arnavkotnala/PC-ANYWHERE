"""Wire protocol and end-to-end crypto shared by the agent and the Android app.

Design notes
------------
The pairing key is 20 random bytes generated once by the agent, shown to the
user as 32 base32 characters. Because it is already full-entropy we derive
subkeys with a plain SHA-256 instead of PBKDF2 -- there is no low-entropy
secret to stretch, and a password KDF would only add cross-language parameters
to get wrong.

    room_id = sha256(b"remotepc-room-v1" + key)[:16].hex()   (32 hex chars)
    aes_key = sha256(b"remotepc-enc-v1"  + key)              (32 bytes)

The relay only ever learns room_id, which is a one-way hash of the key.

Every binary websocket frame is:  nonce(12) || AES-256-GCM(ciphertext || tag)
`cryptography`'s AESGCM and Java's "AES/GCM/NoPadding" with a 128-bit tag
produce byte-identical output in that layout, which is what makes the Python
agent and the Kotlin client interoperable.
"""
import base64
import hashlib
import os
import struct

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

KEY_BYTES = 20
NONCE_BYTES = 12

# --- message types ---
MSG_FRAME = 0x01
MSG_ACK = 0x02
MSG_INPUT = 0x03
MSG_REFRESH = 0x04
MSG_INFO = 0x05
MSG_QUALITY = 0x06

# --- input subtypes ---
IN_MOVE = 0x01
IN_DOWN = 0x02
IN_UP = 0x03
IN_SCROLL = 0x04
IN_KEY = 0x05
IN_TEXT = 0x06
IN_COMBO = 0x07

B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"


def generate_key() -> bytes:
    return os.urandom(KEY_BYTES)


def key_to_string(key: bytes) -> str:
    """32 base32 chars, no padding (20 bytes maps exactly, no '=' to mistype)."""
    return base64.b32encode(key).decode("ascii").rstrip("=")


def key_from_string(s: str) -> bytes:
    """Accept the key with spaces/dashes and in any case, as a human will type it."""
    cleaned = "".join(ch for ch in s.upper() if ch in B32)
    # Humans reliably confuse these with base32's digits; fix them silently.
    if len(cleaned) != 32:
        raise ValueError("pairing key must be 32 base32 characters, got %d" % len(cleaned))
    pad = "=" * ((8 - len(cleaned) % 8) % 8)
    return base64.b32decode(cleaned + pad)


def room_id(key: bytes) -> str:
    return hashlib.sha256(b"remotepc-room-v1" + key).digest()[:16].hex()


def aes_key(key: bytes) -> bytes:
    return hashlib.sha256(b"remotepc-enc-v1" + key).digest()


def format_key_for_display(s: str) -> str:
    return "-".join(s[i:i + 4] for i in range(0, len(s), 4))


class Crypto:
    def __init__(self, key: bytes):
        self.aead = AESGCM(aes_key(key))

    def encrypt(self, plaintext: bytes) -> bytes:
        nonce = os.urandom(NONCE_BYTES)
        return nonce + self.aead.encrypt(nonce, plaintext, None)

    def decrypt(self, blob: bytes) -> bytes:
        if len(blob) < NONCE_BYTES + 16:
            raise ValueError("ciphertext too short")
        return self.aead.decrypt(blob[:NONCE_BYTES], blob[NONCE_BYTES:], None)


# ---------------------------------------------------------------- encoding --

def encode_frame(seq, keyframe, img_w, img_h, cursor, tiles) -> bytes:
    """tiles: iterable of (tx, ty, tw, th, jpeg_bytes)."""
    cx, cy = cursor if cursor else (-1, -1)
    out = [struct.pack(">BIBHHhhH", MSG_FRAME, seq & 0xFFFFFFFF,
                       1 if keyframe else 0, img_w, img_h, cx, cy, len(tiles))]
    for tx, ty, tw, th, jpg in tiles:
        out.append(struct.pack(">HHHHI", tx, ty, tw, th, len(jpg)))
        out.append(jpg)
    return b"".join(out)


def encode_ack(seq) -> bytes:
    return struct.pack(">BI", MSG_ACK, seq & 0xFFFFFFFF)


def encode_refresh() -> bytes:
    return struct.pack(">B", MSG_REFRESH)


def encode_info(payload_json: str) -> bytes:
    return struct.pack(">B", MSG_INFO) + payload_json.encode("utf-8")


def decode(plaintext: bytes):
    """Return (msg_type, parsed) for messages the agent cares about."""
    if not plaintext:
        raise ValueError("empty message")
    t = plaintext[0]
    body = plaintext[1:]

    if t == MSG_ACK:
        return t, struct.unpack(">I", body[:4])[0]
    if t == MSG_REFRESH:
        return t, None
    if t == MSG_QUALITY:
        quality, max_fps, max_width = struct.unpack(">BBH", body[:4])
        return t, {"quality": quality, "max_fps": max_fps, "max_width": max_width}
    if t == MSG_INPUT:
        return t, _decode_input(body)
    if t == MSG_INFO:
        return t, body.decode("utf-8", "replace")
    if t == MSG_FRAME:
        return t, _decode_frame(body)
    raise ValueError("unknown message type 0x%02x" % t)


def _decode_input(body: bytes):
    st = body[0]
    p = body[1:]
    if st == IN_MOVE:
        x, y = struct.unpack(">hh", p[:4]);   return {"k": "move", "x": x, "y": y}
    if st == IN_DOWN:
        b, x, y = struct.unpack(">Bhh", p[:5]); return {"k": "down", "button": b, "x": x, "y": y}
    if st == IN_UP:
        b, x, y = struct.unpack(">Bhh", p[:5]); return {"k": "up", "button": b, "x": x, "y": y}
    if st == IN_SCROLL:
        dy, dx = struct.unpack(">hh", p[:4]); return {"k": "scroll", "dy": dy, "dx": dx}
    if st == IN_KEY:
        down, vk = struct.unpack(">BH", p[:3]); return {"k": "key", "down": bool(down), "vk": vk}
    if st == IN_TEXT:
        return {"k": "text", "text": p.decode("utf-8", "replace")}
    if st == IN_COMBO:
        n = p[0]
        vks = list(struct.unpack(">%dH" % n, p[1:1 + 2 * n]))
        return {"k": "combo", "vks": vks}
    raise ValueError("unknown input subtype 0x%02x" % st)


def _decode_frame(body: bytes):
    """Only used by the test harness; the agent never decodes frames."""
    seq, kf, w, h, cx, cy, n = struct.unpack(">IBHHhhH", body[:15])
    off = 15
    tiles = []
    for _ in range(n):
        tx, ty, tw, th, ln = struct.unpack(">HHHHI", body[off:off + 12]); off += 12
        tiles.append((tx, ty, tw, th, body[off:off + ln])); off += ln
    return {"seq": seq, "keyframe": bool(kf), "w": w, "h": h,
            "cursor": (cx, cy), "tiles": tiles}


# --- encoders used only by the test client (the Kotlin app mirrors these) ---

def encode_input_move(x, y):            return struct.pack(">BBhh", MSG_INPUT, IN_MOVE, x, y)
def encode_input_down(b, x, y):         return struct.pack(">BBBhh", MSG_INPUT, IN_DOWN, b, x, y)
def encode_input_up(b, x, y):           return struct.pack(">BBBhh", MSG_INPUT, IN_UP, b, x, y)
def encode_input_scroll(dy, dx=0):      return struct.pack(">BBhh", MSG_INPUT, IN_SCROLL, dy, dx)
def encode_input_key(down, vk):         return struct.pack(">BBBH", MSG_INPUT, IN_KEY, 1 if down else 0, vk)
def encode_input_text(s):               return struct.pack(">BB", MSG_INPUT, IN_TEXT) + s.encode("utf-8")
def encode_input_combo(vks):            return struct.pack(">BBB", MSG_INPUT, IN_COMBO, len(vks)) + struct.pack(">%dH" % len(vks), *vks)
def encode_quality(q, fps, width):      return struct.pack(">BBBH", MSG_QUALITY, q, fps, width)
