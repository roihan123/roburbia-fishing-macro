"""Win32 low-level screen capture, DirectInput-compatible scan-code keyboard I/O,
global hotkeys (without admin rights), and foreground window detection.

Designed for 64-bit Windows with multi-monitor and DPI-scaling support.
"""

from __future__ import annotations

import atexit
import ctypes
from ctypes import wintypes
import threading
import time
from typing import Optional, Tuple

import numpy as np
from PIL import ImageGrab

# ---------------------------------------------------------------------------
# DPI Awareness (must be called before any Tkinter/GDI coordinate calls)
# ---------------------------------------------------------------------------

_dpi_initialized = False


def init_dpi_awareness() -> None:
    """Use System DPI Awareness (1) instead of Per-Monitor (2).

    Tkinter does not handle WM_DPICHANGED natively, so Per-Monitor DPI causes
    shrunken text and stretched layouts when dragging the window across monitors
    with different Windows scaling (e.g. 100% <-> 125%/150%). System DPI Awareness
    lets Windows DWM smoothly scale the entire window proportionally on every monitor
    while keeping virtual desktop screen-capture coordinates unified.
    """
    global _dpi_initialized
    if _dpi_initialized:
        return
    _dpi_initialized = True
    try:
        # PROCESS_SYSTEM_DPI_AWARE = 1
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


def set_app_user_model_id(app_id: str = "roihan123.roburbia.fishingmacro") -> None:
    """Bind a dedicated Windows Taskbar AppUserModelID so the custom 123 icon
    shows on the taskbar instead of the default Python/Tk feather."""
    try:
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(app_id)
    except Exception:
        pass


def set_window_dark_titlebar(tk_hwnd: int, dark: bool) -> None:
    """Match the native Windows 10/11 title bar to Dark or Light mode."""
    try:
        hwnd = ctypes.windll.user32.GetParent(tk_hwnd) or tk_hwnd
        val = ctypes.c_int(1 if dark else 0)
        dwmapi = ctypes.windll.dwmapi
        # DWMWA_USE_IMMERSIVE_DARK_MODE = 20 (Win11 / Win10 2004+), fallback 19
        res = dwmapi.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(val), ctypes.sizeof(val))
        if res != 0:
            dwmapi.DwmSetWindowAttribute(hwnd, 19, ctypes.byref(val), ctypes.sizeof(val))
    except Exception:
        pass


# ---------------------------------------------------------------------------
# Win32 API bindings (explicit argtypes/restype for 64-bit safety)
# ---------------------------------------------------------------------------

user32 = ctypes.WinDLL("user32", use_last_error=True)
gdi32 = ctypes.WinDLL("gdi32", use_last_error=True)
winmm = ctypes.WinDLL("winmm", use_last_error=True)

winmm.timeBeginPeriod.argtypes = [wintypes.UINT]
winmm.timeBeginPeriod.restype = wintypes.UINT
winmm.timeEndPeriod.argtypes = [wintypes.UINT]
winmm.timeEndPeriod.restype = wintypes.UINT

_timer_boosted = False


def enable_high_res_timer() -> None:
    """Request 1ms Windows sleep granularity so 100Hz vision/reel loops don't
    quantize to 15.6ms (32-64Hz) ticks."""
    global _timer_boosted
    if _timer_boosted:
        return
    try:
        winmm.timeBeginPeriod(1)
        _timer_boosted = True
        atexit.register(disable_high_res_timer)
    except Exception:
        pass


def disable_high_res_timer() -> None:
    global _timer_boosted
    if not _timer_boosted:
        return
    try:
        winmm.timeEndPeriod(1)
    except Exception:
        pass
    _timer_boosted = False

ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32

SM_CXSCREEN = 0
SM_CYSCREEN = 1
SM_XVIRTUALSCREEN = 76
SM_YVIRTUALSCREEN = 77
SM_CXVIRTUALSCREEN = 78
SM_CYVIRTUALSCREEN = 79
SPI_GETWORKAREA = 0x0030

SRCCOPY = 0x00CC0020
CAPTUREBLT = 0x40000000

INPUT_KEYBOARD = 1
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_SCANCODE = 0x0008

VK_SPACE = 0x20
VK_F4 = 0x73
VK_F5 = 0x74
VK_F6 = 0x75
VK_F7 = 0x76
VK_F8 = 0x77
VK_F9 = 0x78
SCAN_SPACE = 0x39  # Hardware scan code for Spacebar

INPUT_MOUSE = 0
MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wintypes.LONG),
        ("dy", wintypes.LONG),
        ("mouseData", wintypes.DWORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wintypes.WORD),
        ("wScan", wintypes.WORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", wintypes.DWORD),
        ("wParamL", wintypes.WORD),
        ("wParamH", wintypes.WORD),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [
        ("mi", MOUSEINPUT),
        ("ki", KEYBDINPUT),
        ("hi", HARDWAREINPUT),
    ]


class INPUT(ctypes.Structure):
    _fields_ = [
        ("type", wintypes.DWORD),
        ("union", _INPUT_UNION),
    ]


class BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [
        ("biSize", wintypes.DWORD),
        ("biWidth", wintypes.LONG),
        ("biHeight", wintypes.LONG),
        ("biPlanes", wintypes.WORD),
        ("biBitCount", wintypes.WORD),
        ("biCompression", wintypes.DWORD),
        ("biSizeImage", wintypes.DWORD),
        ("biXPelsPerMeter", wintypes.LONG),
        ("biYPelsPerMeter", wintypes.LONG),
        ("biClrUsed", wintypes.DWORD),
        ("biClrImportant", wintypes.DWORD),
    ]


class BITMAPINFO(ctypes.Structure):
    _fields_ = [
        ("bmiHeader", BITMAPINFOHEADER),
        ("bmiColors", wintypes.DWORD * 3),
    ]


# Function prototypes
user32.GetSystemMetrics.argtypes = [ctypes.c_int]
user32.GetSystemMetrics.restype = ctypes.c_int

user32.GetDC.argtypes = [wintypes.HWND]
user32.GetDC.restype = wintypes.HDC

user32.ReleaseDC.argtypes = [wintypes.HWND, wintypes.HDC]
user32.ReleaseDC.restype = ctypes.c_int

user32.SendInput.argtypes = [wintypes.UINT, ctypes.POINTER(INPUT), ctypes.c_int]
user32.SendInput.restype = wintypes.UINT

user32.GetAsyncKeyState.argtypes = [ctypes.c_int]
user32.GetAsyncKeyState.restype = ctypes.c_short

user32.GetForegroundWindow.argtypes = []
user32.GetForegroundWindow.restype = wintypes.HWND

user32.GetWindowTextLengthW.argtypes = [wintypes.HWND]
user32.GetWindowTextLengthW.restype = ctypes.c_int

user32.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
user32.GetWindowTextW.restype = ctypes.c_int

user32.GetWindowRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
user32.GetWindowRect.restype = wintypes.BOOL

user32.SystemParametersInfoW.argtypes = [
    wintypes.UINT,
    wintypes.UINT,
    ctypes.c_void_p,
    wintypes.UINT,
]
user32.SystemParametersInfoW.restype = wintypes.BOOL

user32.MapVirtualKeyW.argtypes = [wintypes.UINT, wintypes.UINT]
user32.MapVirtualKeyW.restype = wintypes.UINT

user32.SetCursorPos.argtypes = [ctypes.c_int, ctypes.c_int]
user32.SetCursorPos.restype = wintypes.BOOL

gdi32.CreateCompatibleDC.argtypes = [wintypes.HDC]
gdi32.CreateCompatibleDC.restype = wintypes.HDC

gdi32.CreateDIBSection.argtypes = [
    wintypes.HDC,
    ctypes.c_void_p,
    wintypes.UINT,
    ctypes.POINTER(ctypes.c_void_p),
    wintypes.HANDLE,
    wintypes.DWORD,
]
gdi32.CreateDIBSection.restype = wintypes.HBITMAP

gdi32.SelectObject.argtypes = [wintypes.HDC, wintypes.HGDIOBJ]
gdi32.SelectObject.restype = wintypes.HGDIOBJ

gdi32.DeleteObject.argtypes = [wintypes.HGDIOBJ]
gdi32.DeleteObject.restype = wintypes.BOOL

gdi32.DeleteDC.argtypes = [wintypes.HDC]
gdi32.DeleteDC.restype = wintypes.BOOL

gdi32.BitBlt.argtypes = [
    wintypes.HDC,
    ctypes.c_int,
    ctypes.c_int,
    ctypes.c_int,
    ctypes.c_int,
    wintypes.HDC,
    ctypes.c_int,
    ctypes.c_int,
    wintypes.DWORD,
]
gdi32.BitBlt.restype = wintypes.BOOL


# ---------------------------------------------------------------------------
# Virtual Desktop & Window Focus Helpers
# ---------------------------------------------------------------------------

def get_virtual_screen_rect() -> Tuple[int, int, int, int]:
    """Return (x, y, width, height) of the entire multi-monitor virtual desktop."""
    init_dpi_awareness()
    vx = user32.GetSystemMetrics(SM_XVIRTUALSCREEN)
    vy = user32.GetSystemMetrics(SM_YVIRTUALSCREEN)
    vw = user32.GetSystemMetrics(SM_CXVIRTUALSCREEN)
    vh = user32.GetSystemMetrics(SM_CYVIRTUALSCREEN)
    return vx, vy, vw, vh


def get_primary_screen_size() -> Tuple[int, int]:
    """Return (width, height) of the primary monitor."""
    init_dpi_awareness()
    w = int(user32.GetSystemMetrics(SM_CXSCREEN))
    h = int(user32.GetSystemMetrics(SM_CYSCREEN))
    return max(1, w), max(1, h)


def get_work_area_rect() -> Tuple[int, int, int, int]:
    """Return (x, y, width, height) of the primary monitor usable work area
    (excluding the Windows taskbar)."""
    init_dpi_awareness()
    rect = wintypes.RECT()
    if user32.SystemParametersInfoW(SPI_GETWORKAREA, 0, ctypes.byref(rect), 0):
        w = int(rect.right - rect.left)
        h = int(rect.bottom - rect.top)
        if w > 0 and h > 0:
            return int(rect.left), int(rect.top), w, h
    sw, sh = get_primary_screen_size()
    return 0, 0, sw, max(200, sh - 48)


def get_foreground_window_title() -> str:
    hwnd = user32.GetForegroundWindow()
    if not hwnd:
        return ""
    length = user32.GetWindowTextLengthW(hwnd)
    if length <= 0:
        return ""
    buf = ctypes.create_unicode_buffer(length + 1)
    user32.GetWindowTextW(hwnd, buf, length + 1)
    return buf.value


def is_roblox_focused() -> bool:
    title = get_foreground_window_title().lower()
    return "roblox" in title


def get_foreground_window_rect() -> Optional[Tuple[int, int, int, int]]:
    """Return (x, y, w, h) of the active foreground window in virtual screen coords."""
    hwnd = user32.GetForegroundWindow()
    if not hwnd:
        return None
    rect = wintypes.RECT()
    if not user32.GetWindowRect(hwnd, ctypes.byref(rect)):
        return None
    w = rect.right - rect.left
    h = rect.bottom - rect.top
    if w <= 0 or h <= 0:
        return None
    return int(rect.left), int(rect.top), int(w), int(h)


# ---------------------------------------------------------------------------
# Fast Multi-Monitor Screen Capture (GDI CreateDIBSection + BitBlt)
# ---------------------------------------------------------------------------

class RegionCapturer:
    """Reusable zero-allocation Win32 BitBlt capturer for a screen rectangle.

    Returns BGR numpy arrays (OpenCV format) in ~1-2 ms per frame.
    Falls back to PIL.ImageGrab if GDI fails.
    """

    def __init__(self) -> None:
        init_dpi_awareness()
        self._lock = threading.Lock()
        self._w = 0
        self._h = 0
        self._hdc_screen: Optional[int] = None
        self._hdc_mem: Optional[int] = None
        self._hbmp: Optional[int] = None
        self._old_obj: Optional[int] = None
        self._bits = ctypes.c_void_p()

    def _ensure_surface(self, w: int, h: int) -> bool:
        if self._hbmp and self._w == w and self._h == h:
            return True
        self._release_surface()

        hdc_screen = user32.GetDC(0)
        if not hdc_screen:
            return False
        hdc_mem = gdi32.CreateCompatibleDC(hdc_screen)
        if not hdc_mem:
            user32.ReleaseDC(0, hdc_screen)
            return False

        bmi = BITMAPINFO()
        bmi.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        bmi.bmiHeader.biWidth = w
        bmi.bmiHeader.biHeight = -h  # Top-down DIB
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = 0

        bits = ctypes.c_void_p()
        hbmp = gdi32.CreateDIBSection(
            hdc_mem, ctypes.byref(bmi), 0, ctypes.byref(bits), None, 0
        )
        if not hbmp or not bits.value:
            gdi32.DeleteDC(hdc_mem)
            user32.ReleaseDC(0, hdc_screen)
            return False

        old_obj = gdi32.SelectObject(hdc_mem, hbmp)
        self._hdc_screen = hdc_screen
        self._hdc_mem = hdc_mem
        self._hbmp = hbmp
        self._old_obj = old_obj
        self._bits = bits
        self._w = w
        self._h = h
        return True

    def _release_surface(self) -> None:
        if self._hdc_mem and self._old_obj:
            gdi32.SelectObject(self._hdc_mem, self._old_obj)
        if self._hbmp:
            gdi32.DeleteObject(self._hbmp)
        if self._hdc_mem:
            gdi32.DeleteDC(self._hdc_mem)
        if self._hdc_screen:
            user32.ReleaseDC(0, self._hdc_screen)
        self._hdc_screen = None
        self._hdc_mem = None
        self._hbmp = None
        self._old_obj = None
        self._bits = ctypes.c_void_p()
        self._w = 0
        self._h = 0

    def grab(self, rect: Tuple[int, int, int, int]) -> Optional[np.ndarray]:
        """Capture rect=(x, y, w, h) in virtual screen coords as BGR uint8 array."""
        x, y, w, h = (int(rect[0]), int(rect[1]), int(rect[2]), int(rect[3]))
        if w <= 0 or h <= 0:
            return None

        with self._lock:
            if self._ensure_surface(w, h):
                ok = gdi32.BitBlt(
                    self._hdc_mem, 0, 0, w, h, self._hdc_screen, x, y, SRCCOPY
                )
                if ok and self._bits.value:
                    raw = (ctypes.c_ubyte * (w * h * 4)).from_address(self._bits.value)
                    bgra = np.frombuffer(raw, dtype=np.uint8).reshape((h, w, 4))
                    return bgra[:, :, :3].copy()
                # Surface might have become stale (display change/lock); reset once
                self._release_surface()

        # Fallback via PIL.ImageGrab (supports multi-monitor with all_screens=True)
        try:
            pil_img = ImageGrab.grab(bbox=(x, y, x + w, y + h), all_screens=True)
            rgb = np.asarray(pil_img, dtype=np.uint8)
            return rgb[:, :, ::-1].copy()
        except Exception:
            return None

    def close(self) -> None:
        with self._lock:
            self._release_surface()

    def __del__(self) -> None:
        try:
            self.close()
        except Exception:
            pass


def grab_virtual_desktop_rgb() -> Optional[Tuple[Tuple[int, int, int, int], np.ndarray]]:
    """Capture the entire virtual desktop as an RGB array for freeze-frame calibration."""
    rect = get_virtual_screen_rect()
    cap = RegionCapturer()
    try:
        bgr = cap.grab(rect)
    finally:
        cap.close()
    if bgr is None:
        return None
    return rect, bgr[:, :, ::-1].copy()


# ---------------------------------------------------------------------------
# DirectInput-Compatible Spacebar Controller (Hardware Scan Codes)
# ---------------------------------------------------------------------------

class SpaceKeyController:
    """Thread-safe Spacebar sender using Win32 SendInput + hardware scan code 0x39.

    Tracks logical pressed state and registers an atexit hook so Space is never
    left stuck down when pausing, switching windows, or exiting.
    """

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._is_down = False
        self._scan = int(user32.MapVirtualKeyW(VK_SPACE, 0)) or SCAN_SPACE
        atexit.register(self.force_release)

    @property
    def is_down(self) -> bool:
        return self._is_down

    def _send(self, key_up: bool) -> None:
        flags = KEYEVENTF_SCANCODE | (KEYEVENTF_KEYUP if key_up else 0)
        inp = INPUT()
        inp.type = INPUT_KEYBOARD
        inp.union.ki = KEYBDINPUT(
            wVk=0,
            wScan=self._scan,
            dwFlags=flags,
            time=0,
            dwExtraInfo=0,
        )
        user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(INPUT))

    def set_pressed(self, down: bool) -> None:
        with self._lock:
            if down == self._is_down:
                return
            self._send(key_up=not down)
            self._is_down = down

    def press(self) -> None:
        self.set_pressed(True)

    def release(self) -> None:
        self.set_pressed(False)

    def force_press(self) -> None:
        """Always emit a fresh key-down scan code even if tracked state was stale."""
        with self._lock:
            self._send(key_up=False)
            self._is_down = True

    def force_release(self) -> None:
        """Always emit a key-up event even if tracked state is already False."""
        with self._lock:
            self._send(key_up=True)
            self._is_down = False

    def tap(self, hold_sec: float = 0.07) -> None:
        self.press()
        time.sleep(max(0.02, hold_sec))
        self.release()


class MouseButtonController:
    """Thread-safe Win32 left-mouse click/hold controller for Roblox UI buttons.

    Performs a tiny relative mouse nudge after SetCursorPos so Roblox's UI hover
    system immediately recognizes the button under the cursor.
    """

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._is_down = False
        atexit.register(self.force_release)

    @property
    def is_down(self) -> bool:
        return self._is_down

    def _send_mouse(self, flags: int, dx: int = 0, dy: int = 0) -> None:
        inp = INPUT()
        inp.type = INPUT_MOUSE
        inp.union.mi = MOUSEINPUT(
            dx=dx,
            dy=dy,
            mouseData=0,
            dwFlags=flags,
            time=0,
            dwExtraInfo=0,
        )
        user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(INPUT))

    def move_to(self, x: int, y: int) -> None:
        user32.SetCursorPos(int(x), int(y))
        # Tiny relative nudge triggers Roblox GuiButton hover hit-testing
        self._send_mouse(MOUSEEVENTF_MOVE, dx=1, dy=0)
        time.sleep(0.01)
        self._send_mouse(MOUSEEVENTF_MOVE, dx=-1, dy=0)

    def press_at(self, x: int, y: int) -> None:
        with self._lock:
            self.move_to(x, y)
            time.sleep(0.015)
            if not self._is_down:
                self._send_mouse(MOUSEEVENTF_LEFTDOWN)
                self._is_down = True

    def release(self, park_xy: Optional[Tuple[int, int]] = None) -> None:
        with self._lock:
            if self._is_down:
                self._send_mouse(MOUSEEVENTF_LEFTUP)
                self._is_down = False
            if park_xy is not None:
                # Move cursor off the circular button so the white hand icon
                # never obscures CAST / REEL IN / HOOK! detection
                user32.SetCursorPos(int(park_xy[0]), int(park_xy[1]))

    def force_release(self) -> None:
        with self._lock:
            if self._is_down:
                self._send_mouse(MOUSEEVENTF_LEFTUP)
                self._is_down = False

    def click_at(
        self,
        x: int,
        y: int,
        hold_sec: float = 0.06,
        park_xy: Optional[Tuple[int, int]] = None,
    ) -> None:
        self.press_at(x, y)
        time.sleep(max(0.02, hold_sec))
        self.release(park_xy=park_xy)


# ---------------------------------------------------------------------------
# Lightweight Global Hotkey Watcher (No Admin Privileges, Works Over Roblox)
# ---------------------------------------------------------------------------

class HotkeyWatcher:
    """Polls Win32 GetAsyncKeyState for rising edges on registered virtual keys."""

    def __init__(self, bindings: dict[int, callable], poll_hz: float = 40.0) -> None:
        self._bindings = dict(bindings)
        self._interval = 1.0 / poll_hz
        self._prev_down = {vk: False for vk in self._bindings}
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, daemon=True, name="HotkeyWatcher")
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()

    def _run(self) -> None:
        while not self._stop.is_set():
            for vk, callback in self._bindings.items():
                down = bool(user32.GetAsyncKeyState(vk) & 0x8000)
                if down and not self._prev_down[vk]:
                    try:
                        callback()
                    except Exception:
                        pass
                self._prev_down[vk] = down
            time.sleep(self._interval)
