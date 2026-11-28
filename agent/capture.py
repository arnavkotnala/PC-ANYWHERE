"""Screen capture with tile-delta encoding.

Rather than shipping a full image every frame, the screen is downscaled, cut
into a grid of tiles, and only tiles whose pixels changed since the last frame
we *sent* are re-encoded as JPEG. For normal desktop work (typing, scrolling a
document, switching windows) this is a handful of kilobytes per frame instead
of hundreds, which is what makes the free Render tier viable.

The delta is computed against the last frame successfully handed to the relay,
not the last frame captured. If those diverge -- because a send was skipped
while waiting for an ack -- the client's image would silently rot.
"""
import io

import mss
import numpy as np
from PIL import Image

TILE = 128


class ScreenCapture:
    def __init__(self, monitor_index=1, max_width=1280, quality=55):
        self.monitor_index = monitor_index
        self.max_width = max_width
        self.quality = quality
        self._sct = mss.mss()
        self._prev = None          # last frame actually sent, scaled, RGB uint8
        self.img_w = 0
        self.img_h = 0

    @property
    def monitor(self):
        mons = self._sct.monitors
        idx = self.monitor_index
        if idx < 0 or idx >= len(mons):
            idx = 1 if len(mons) > 1 else 0
        return mons[idx]

    def monitor_list(self):
        return self._sct.monitors

    def invalidate(self):
        """Force the next frame to be a full keyframe."""
        self._prev = None

    def set_quality(self, quality=None, max_width=None):
        changed = False
        if quality is not None and quality != self.quality:
            self.quality = max(20, min(95, int(quality))); changed = True
        if max_width is not None and max_width != self.max_width:
            self.max_width = max(320, min(2560, int(max_width))); changed = True
        if changed:
            self.invalidate()   # geometry/quality change invalidates the client's tiles

    def _grab_scaled(self):
        mon = self.monitor
        raw = self._sct.grab(mon)
        # mss hands back BGRA; drop alpha and flip to RGB without a copy per pixel.
        arr = np.asarray(raw)[:, :, :3][:, :, ::-1]
        src_h, src_w = arr.shape[:2]

        if src_w > self.max_width:
            new_w = self.max_width
            new_h = max(1, int(round(src_h * new_w / src_w)))
            img = Image.fromarray(np.ascontiguousarray(arr), "RGB").resize(
                (new_w, new_h), Image.BILINEAR)
            arr = np.asarray(img)
        else:
            arr = np.ascontiguousarray(arr)
        return arr, mon

    def next_frame(self, force_key=False):
        """Return (tiles, img_w, img_h, is_keyframe, scaled_array).

        `scaled_array` is handed back so the caller can commit it as the new
        baseline only once the frame is actually on the wire.
        """
        arr, _mon = self._grab_scaled()
        h, w = arr.shape[:2]
        self.img_w, self.img_h = w, h

        keyframe = force_key or self._prev is None or self._prev.shape != arr.shape
        tiles = []
        for ty in range(0, h, TILE):
            th = min(TILE, h - ty)
            for tx in range(0, w, TILE):
                tw = min(TILE, w - tx)
                block = arr[ty:ty + th, tx:tx + tw]
                if not keyframe:
                    old = self._prev[ty:ty + th, tx:tx + tw]
                    if np.array_equal(block, old):
                        continue
                tiles.append((tx, ty, tw, th, self._encode(block)))
        return tiles, w, h, keyframe, arr

    def commit(self, arr):
        self._prev = arr

    def _encode(self, block):
        buf = io.BytesIO()
        Image.fromarray(np.ascontiguousarray(block), "RGB").save(
            buf, format="JPEG", quality=self.quality, optimize=False, subsampling=2)
        return buf.getvalue()

    def image_to_screen(self, ix, iy):
        """Map a client-space pixel back to a desktop pixel."""
        mon = self.monitor
        if self.img_w <= 0 or self.img_h <= 0:
            return mon["left"], mon["top"]
        sx = mon["left"] + ix * (mon["width"] / float(self.img_w))
        sy = mon["top"] + iy * (mon["height"] / float(self.img_h))
        return int(round(sx)), int(round(sy))

    def screen_to_image(self, sx, sy):
        mon = self.monitor
        if mon["width"] <= 0 or mon["height"] <= 0:
            return -1, -1
        ix = (sx - mon["left"]) * (self.img_w / float(mon["width"]))
        iy = (sy - mon["top"]) * (self.img_h / float(mon["height"]))
        if ix < 0 or iy < 0 or ix > self.img_w or iy > self.img_h:
            return -1, -1
        return int(round(ix)), int(round(iy))

    def close(self):
        try:
            self._sct.close()
        except Exception:
            pass
