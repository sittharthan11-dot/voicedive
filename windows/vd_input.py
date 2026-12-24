"""Windows hands and eyes: mouse, keyboard, screenshot and the list of things on screen."""
import ctypes
import math
import subprocess
import time
from ctypes import wintypes

from PIL import Image, ImageGrab

user32 = ctypes.WinDLL("user32", use_last_error=True)
kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

ULONG_PTR = ctypes.c_size_t


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG), ("mouseData", wintypes.DWORD),
                ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR)]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [("wVk", wintypes.WORD), ("wScan", wintypes.WORD), ("dwFlags", wintypes.DWORD),
                ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR)]


class _U(ctypes.Union):
    _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [("type", wintypes.DWORD), ("u", _U)]


BUTTONS = {"left": (0x0002, 0x0004), "right": (0x0008, 0x0010), "middle": (0x0020, 0x0040)}

VK = {"ctrl": 0x11, "control": 0x11, "shift": 0x10, "alt": 0x12, "win": 0x5B, "enter": 0x0D, "return": 0x0D,
      "esc": 0x1B, "escape": 0x1B, "tab": 0x09, "space": 0x20, "backspace": 0x08, "delete": 0x2E, "del": 0x2E,
      "insert": 0x2D, "home": 0x24, "end": 0x23, "pageup": 0x21, "pagedown": 0x22, "left": 0x25, "up": 0x26,
      "right": 0x27, "down": 0x28, "capslock": 0x14, "printscreen": 0x2C, "volumeup": 0xAF, "volumedown": 0xAE,
      "mute": 0xAD, "playpause": 0xB3, "next": 0xB0, "previous": 0xB1, "plus": 0xBB, "minus": 0xBD,
      "comma": 0xBC, "period": 0xBE}
for _n in range(1, 13):
    VK["f%d" % _n] = 0x6F + _n
for _n in range(10):
    VK["numpad%d" % _n] = 0x60 + _n
EXTENDED = {0x5B, 0x2E, 0x2D, 0x24, 0x23, 0x21, 0x22, 0x25, 0x26, 0x27, 0x28, 0x2C, 0xAF, 0xAE, 0xAD, 0xB3, 0xB0, 0xB1}


def dpi_aware():
    try:
        user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))
    except Exception:
        user32.SetProcessDPIAware()


def _send(*items):
    arr = (INPUT * len(items))(*items)
    if user32.SendInput(len(items), arr, ctypes.sizeof(INPUT)) != len(items):
        raise OSError("Windows blocked the input (the window may be running as administrator)")


def _mouse(flags, data=0):
    i = INPUT(type=0)
    i.u.mi = MOUSEINPUT(0, 0, data & 0xFFFFFFFF, flags, 0, 0)
    _send(i)


def screen_size():
    return user32.GetSystemMetrics(0), user32.GetSystemMetrics(1)


def cursor():
    p = wintypes.POINT()
    user32.GetCursorPos(ctypes.byref(p))
    return p.x, p.y


def move(x, y, ms=120):
    """Glides there, so the owner can follow it and apps get real mouse movement."""
    x0, y0 = cursor()
    n = max(1, int(ms / 8))
    for k in range(1, n + 1):
        t = k / n
        t = t * t * (3 - 2 * t)
        user32.SetCursorPos(round(x0 + (x - x0) * t), round(y0 + (y - y0) * t))
        _mouse(0x0001)  # tells games and 3D apps that the mouse moved
        if k < n:
            time.sleep(0.008)


def click(x, y, button="left", count=1, hold_ms=40):
    move(x, y)
    down, up = BUTTONS.get(button, BUTTONS["left"])
    for _ in range(count):
        _mouse(down)
        time.sleep(hold_ms / 1000)
        _mouse(up)
        time.sleep(0.05)


def drag(points, button="left", ms=500):
    """Presses at the first point, moves through the others, lets go."""
    down, up = BUTTONS.get(button, BUTTONS["left"])
    move(*points[0])
    _mouse(down)
    try:
        time.sleep(0.06)
        total = sum(math.dist(a, b) for a, b in zip(points, points[1:])) or 1
        for a, b in zip(points, points[1:]):
            move(*b, ms=max(16, ms * math.dist(a, b) / total))
        time.sleep(0.06)
    finally:
        _mouse(up)


def scroll(x, y, clicks):
    move(x, y)
    for _ in range(min(abs(int(clicks)), 50)):
        _mouse(0x0800, 120 if clicks > 0 else -120)
        time.sleep(0.015)


def vk_of(name):
    n = name.strip().lower()
    if n in VK:
        return VK[n]
    if len(n) == 1:
        v = user32.VkKeyScanW(ctypes.c_wchar(n)) & 0xFF
        if v != 0xFF:
            return v
    raise ValueError("unknown key '%s'" % name)


def _key(vk, up=False):
    # Scan codes too: many games ignore plain virtual keys.
    i = INPUT(type=1)
    flags = (0x0002 if up else 0) | (0x0001 if vk in EXTENDED else 0)
    i.u.ki = KEYBDINPUT(vk, user32.MapVirtualKeyW(vk, 0), flags, 0, 0)
    _send(i)


def hotkey(combo, hold_ms=40):
    text = combo.strip().lower()
    names = ["plus" if n == "" else n for n in text.replace("++", "+plus").split("+")] if text != "+" else ["plus"]
    vks = [vk_of(n) for n in names]
    pressed = []
    try:
        for v in vks:
            _key(v)
            pressed.append(v)
            time.sleep(0.015)
        time.sleep(hold_ms / 1000)
    finally:
        for v in reversed(pressed):
            _key(v, up=True)


def type_text(text, stopped=lambda: False):
    for ch in text:
        if stopped():
            return
        if ch == "\n":
            hotkey("enter", 10)
            continue
        if ch == "\t":
            hotkey("tab", 10)
            continue
        raw = ch.encode("utf-16-le")
        for k in range(0, len(raw), 2):
            code = int.from_bytes(raw[k:k + 2], "little")
            for up in (0, 0x0002):
                i = INPUT(type=1)
                i.u.ki = KEYBDINPUT(0, code, 0x0004 | up, 0, 0)
                _send(i)
        time.sleep(0.008)


def screenshot():
    return ImageGrab.grab().convert("RGB")


def thumb(img):
    return img.convert("L").resize((64, 64), Image.BILINEAR).tobytes()


def foreground():
    """(window title, program file name) of the window in front."""
    h = user32.GetForegroundWindow()
    buf = ctypes.create_unicode_buffer(300)
    user32.GetWindowTextW(h, buf, 300)
    pid = wintypes.DWORD()
    user32.GetWindowThreadProcessId(h, ctypes.byref(pid))
    exe = ""
    p = kernel32.OpenProcess(0x1000, False, pid.value)
    if p:
        name = ctypes.create_unicode_buffer(500)
        size = wintypes.DWORD(500)
        if kernel32.QueryFullProcessImageNameW(p, 0, name, ctypes.byref(size)):
            exe = name.value.rsplit("\\", 1)[-1].lower()
        kernel32.CloseHandle(p)
    return buf.value, exe


USEFUL = {"ButtonControl", "EditControl", "HyperlinkControl", "MenuItemControl", "TabItemControl", "ListItemControl",
          "CheckBoxControl", "RadioButtonControl", "ComboBoxControl", "SliderControl", "TreeItemControl",
          "DocumentControl", "SplitButtonControl", "TextControl", "DataItemControl"}


def elements(limit=110, seconds=1.6):
    """Named controls in the front window. Stops early in huge windows so a step never hangs."""
    import uiautomation as auto
    out = []
    end = time.time() + seconds
    w, h = screen_size()
    with auto.UIAutomationInitializerInThread():
        root = auto.ControlFromHandle(user32.GetForegroundWindow())
        queue = [root] if root else []
        while queue and len(out) < limit and time.time() < end:
            c = queue.pop(0)
            try:
                r = c.BoundingRectangle
                name = (c.Name or "").strip().replace("\n", " ")[:60]
                kind = c.ControlTypeName
                visible = r.right > r.left and r.bottom > r.top and r.right > 0 and r.bottom > 0 and r.left < w and r.top < h
                if visible and kind in USEFUL and (name or kind in ("EditControl", "DocumentControl")):
                    out.append({"id": len(out) + 1, "kind": kind[:-7], "name": name,
                                "x": (max(r.left, 0) + min(r.right, w)) // 2, "y": (max(r.top, 0) + min(r.bottom, h)) // 2})
                if visible or c is root:
                    queue.extend(c.GetChildren())
            except Exception:
                continue
    return out


def on_password_field():
    import uiautomation as auto
    try:
        with auto.UIAutomationInitializerInThread():
            f = auto.GetFocusedControl()
            return bool(f and f.Element.CurrentIsPassword)
    except Exception:
        return False


_apps = None


def start_apps():
    global _apps
    if _apps is None:
        r = subprocess.run(["powershell", "-NoProfile", "-Command",
                            "[Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-StartApps | % { $_.Name + \"`t\" + $_.AppID }"],
                           capture_output=True, creationflags=0x08000000, timeout=25)
        _apps = [tuple(l.split("\t", 1)) for l in r.stdout.decode("utf-8", "ignore").splitlines() if "\t" in l]
    return _apps


def find_app(name):
    q = name.lower().strip()
    apps = start_apps()
    for test in (lambda n: n == q, lambda n: n.startswith(q), lambda n: q in n,
                 lambda n: all(p in n for p in q.split())):
        hit = next((a for a in apps if test(a[0].lower())), None)
        if hit:
            return hit
    return None


def launch(app_id):
    subprocess.Popen(["explorer.exe", "shell:AppsFolder\\" + app_id])
