"""Windows input injection via SendInput, plus the process-wide setup
(DPI awareness, sleep inhibition) the agent needs to behave correctly.

Why SendInput and not keybd_event/mouse_event: the latter are legacy shims that
ignore per-monitor DPI and cannot emit Unicode. SendInput handles both.

Known limitation (inherent to a user-mode process): input cannot reach the
secure desktop, so the lock screen, UAC elevation prompts and Ctrl+Alt+Del are
not controllable. That needs a SYSTEM-level service and is out of scope.
"""
import ctypes
import ctypes.wintypes as w

user32 = ctypes.WinDLL("user32", use_last_error=True)
kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

ULONG_PTR = ctypes.c_ulonglong if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_ulong

INPUT_MOUSE, INPUT_KEYBOARD = 0, 1

MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP = 0x0002, 0x0004
MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP = 0x0008, 0x0010
MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP = 0x0020, 0x0040
MOUSEEVENTF_WHEEL, MOUSEEVENTF_HWHEEL = 0x0800, 0x1000
MOUSEEVENTF_ABSOLUTE, MOUSEEVENTF_VIRTUALDESK = 0x8000, 0x4000

KEYEVENTF_EXTENDEDKEY = 0x0001
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004

SM_XVIRTUALSCREEN, SM_YVIRTUALSCREEN = 76, 77
SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN = 78, 79

# Keys that must carry the extended-key flag or Windows maps them to the numpad.
EXTENDED_VKS = {0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28,
                0x2D, 0x2E, 0x5B, 0x5C, 0x5D, 0x90, 0xA3, 0xA5}


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [("dx", w.LONG), ("dy", w.LONG), ("mouseData", w.DWORD),
                ("dwFlags", w.DWORD), ("time", w.DWORD), ("dwExtraInfo", ULONG_PTR)]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [("wVk", w.WORD), ("wScan", w.WORD), ("dwFlags", w.DWORD),
                ("time", w.DWORD), ("dwExtraInfo", ULONG_PTR)]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [("uMsg", w.DWORD), ("wParamL", w.WORD), ("wParamH", w.WORD)]


class _IUNION(ctypes.Union):
    _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]


class INPUT(ctypes.Structure):
    _anonymous_ = ("u",)
    _fields_ = [("type", w.DWORD), ("u", _IUNION)]


user32.SendInput.argtypes = (w.UINT, ctypes.POINTER(INPUT), ctypes.c_int)
user32.SendInput.restype = w.UINT


def _send(*inputs):
    n = len(inputs)
    arr = (INPUT * n)(*inputs)
    sent = user32.SendInput(n, arr, ctypes.sizeof(INPUT))
    if sent != n:
        raise ctypes.WinError(ctypes.get_last_error())


def setup_process():
    """Must run before any capture or coordinate maths.

    Without per-monitor DPI awareness, Windows lies to the process about screen
    dimensions on a scaled display: captured pixels and SendInput coordinates
    end up in different coordinate spaces and clicks land in the wrong place.
    """
    try:
        # DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2
        user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))
    except Exception:
        try:
            ctypes.WinDLL("shcore").SetProcessDpiAwareness(2)   # PROCESS_PER_MONITOR_DPI_AWARE
        except Exception:
            try:
                user32.SetProcessDPIAware()
            except Exception:
                pass


def inhibit_sleep():
    """Keep the machine awake and the display on for the whole session.

    ES_DISPLAY_REQUIRED matters as much as ES_SYSTEM_REQUIRED: when the display
    sleeps, the desktop composition stops updating and captured frames freeze.
    """
    ES_CONTINUOUS, ES_SYSTEM_REQUIRED, ES_DISPLAY_REQUIRED = 0x80000000, 0x00000001, 0x00000002
    kernel32.SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED)


def release_sleep():
    kernel32.SetThreadExecutionState(0x80000000)


def virtual_screen():
    g = user32.GetSystemMetrics
    return g(SM_XVIRTUALSCREEN), g(SM_YVIRTUALSCREEN), g(SM_CXVIRTUALSCREEN), g(SM_CYVIRTUALSCREEN)


def cursor_pos():
    pt = w.POINT()
    user32.GetCursorPos(ctypes.byref(pt))
    return pt.x, pt.y


def move_abs(screen_x, screen_y):
    """Move to an absolute virtual-desktop pixel coordinate.

    SendInput's absolute mode uses a 0..65535 range across the whole virtual
    desktop, so a multi-monitor setup needs the virtual origin subtracted first.
    """
    vx, vy, vw, vh = virtual_screen()
    if vw <= 1 or vh <= 1:
        return
    nx = int(round((screen_x - vx) * 65535.0 / (vw - 1)))
    ny = int(round((screen_y - vy) * 65535.0 / (vh - 1)))
    nx = max(0, min(65535, nx)); ny = max(0, min(65535, ny))
    mi = MOUSEINPUT(nx, ny, 0, MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK, 0, 0)
    _send(INPUT(type=INPUT_MOUSE, mi=mi))


_BUTTONS = {
    0: (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
    1: (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
    2: (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
}


def button(down, btn=0):
    dn, up = _BUTTONS.get(btn, _BUTTONS[0])
    mi = MOUSEINPUT(0, 0, 0, dn if down else up, 0, 0)
    _send(INPUT(type=INPUT_MOUSE, mi=mi))


def scroll(notches_y, notches_x=0):
    if notches_y:
        mi = MOUSEINPUT(0, 0, int(notches_y) * 120, MOUSEEVENTF_WHEEL, 0, 0)
        _send(INPUT(type=INPUT_MOUSE, mi=mi))
    if notches_x:
        mi = MOUSEINPUT(0, 0, int(notches_x) * 120, MOUSEEVENTF_HWHEEL, 0, 0)
        _send(INPUT(type=INPUT_MOUSE, mi=mi))


def key(vk, down=True):
    flags = KEYEVENTF_EXTENDEDKEY if vk in EXTENDED_VKS else 0
    if not down:
        flags |= KEYEVENTF_KEYUP
    scan = user32.MapVirtualKeyW(vk, 0)
    ki = KEYBDINPUT(vk, scan, flags, 0, 0)
    _send(INPUT(type=INPUT_KEYBOARD, ki=ki))


def tap(vk):
    key(vk, True); key(vk, False)


def combo(vks):
    """Press in order, release in reverse -- e.g. [CTRL, SHIFT, ESC]."""
    for vk in vks:
        key(vk, True)
    for vk in reversed(vks):
        key(vk, False)


def type_text(text):
    """Inject literal text, independent of the host keyboard layout.

    KEYEVENTF_UNICODE takes UTF-16 code units, so astral characters (emoji)
    must be sent as their two surrogates -- which encoding to utf-16-le and
    walking it two bytes at a time does for free.
    """
    buf = text.encode("utf-16-le")
    units = [int.from_bytes(buf[i:i + 2], "little") for i in range(0, len(buf), 2)]
    for u in units:
        for up in (False, True):
            flags = KEYEVENTF_UNICODE | (KEYEVENTF_KEYUP if up else 0)
            ki = KEYBDINPUT(0, u, flags, 0, 0)
            _send(INPUT(type=INPUT_KEYBOARD, ki=ki))
