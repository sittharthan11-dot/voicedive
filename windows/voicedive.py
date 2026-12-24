"""VoiceDive for Windows: a small bar at the bottom of the screen that you talk to."""
import array
import base64
import ctypes
import io
import json
import math
import os
import queue
import sys
import threading
import time
import tkinter as tk
import wave
from ctypes import wintypes

import vd_input as win
from vd_agent import Agent, Gemini

VERSION = "0.8"
HOME = os.path.join(os.environ.get("APPDATA", os.path.expanduser("~")), "VoiceDive")
BG, FG, MUTED = "#17181d", "#ffffff", "#a9adb8"
KEYED = "#010203"  # this colour is see-through


# ------------------------------------------------------------------ settings (the key is encrypted for this Windows user)

class BLOB(ctypes.Structure):
    _fields_ = [("n", wintypes.DWORD), ("p", ctypes.POINTER(ctypes.c_char))]


def _dpapi(name, data):
    src = BLOB(len(data), ctypes.cast(ctypes.create_string_buffer(data, len(data)), ctypes.POINTER(ctypes.c_char)))
    out = BLOB()
    if not getattr(ctypes.windll.crypt32, name)(ctypes.byref(src), None, None, None, None, 1, ctypes.byref(out)):
        raise OSError("couldn't protect the key")
    data = ctypes.string_at(out.p, out.n)
    ctypes.windll.kernel32.LocalFree(ctypes.cast(out.p, ctypes.c_void_p))
    return data


def load_key():
    try:
        with open(os.path.join(HOME, "key"), "rb") as f:
            return _dpapi("CryptUnprotectData", f.read()).decode()
    except Exception:
        return ""


def save_key(k):
    os.makedirs(HOME, exist_ok=True)
    with open(os.path.join(HOME, "key"), "wb") as f:
        f.write(_dpapi("CryptProtectData", k.encode()))


def log(line):
    try:
        os.makedirs(HOME, exist_ok=True)
        p = os.path.join(HOME, "log.txt")
        if os.path.exists(p) and os.path.getsize(p) > 500_000:
            os.replace(p, p + ".old")
        with open(p, "a", encoding="utf-8") as f:
            f.write(time.strftime("%H:%M:%S ") + line + "\n")
    except OSError:
        pass


# ------------------------------------------------------------------ voice

class Mic:
    """Records until you stop talking."""
    RATE = 16000

    def __init__(self):
        self.level = 0.0
        self.end = threading.Event()

    def record(self, longest=25):
        import sounddevice as sd
        self.end.clear()
        got, q = [], queue.Queue()
        with sd.RawInputStream(samplerate=self.RATE, channels=1, dtype="int16", blocksize=800,
                               callback=lambda d, n, t, s: q.put(bytes(d))):
            noise, spoke, quiet, t0 = None, False, 0.0, time.time()
            while time.time() - t0 < longest and not self.end.is_set():
                try:
                    d = q.get(timeout=1)
                except queue.Empty:
                    break
                got.append(d)
                a = array.array("h", d)
                rms = math.sqrt(sum(x * x for x in a) / len(a))
                noise = rms if noise is None else min(noise * 1.02 + 0.5, rms if rms < noise else noise * 1.02 + 0.5)
                self.level = min(1.0, rms / 4000)
                if rms > max(220, noise * 2.6):
                    spoke, quiet = True, 0.0
                else:
                    quiet += 0.05
                if spoke and quiet > 1.1 or not spoke and quiet > 7:
                    break
        self.level = 0.0
        if not spoke and not self.end.is_set():
            return None
        b = io.BytesIO()
        with wave.open(b, "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(self.RATE)
            w.writeframes(b"".join(got))
        return b.getvalue()


# ------------------------------------------------------------------ the bar

class Bar:
    def __init__(self):
        self.root = r = tk.Tk()
        self.k = k = r.winfo_fpixels("1i") / 96
        r.overrideredirect(True)
        r.attributes("-topmost", True)
        r.attributes("-transparentcolor", KEYED)
        r.configure(bg=KEYED)
        self.calls = queue.Queue()
        self.feed = []
        self.answer = None
        self.hide_at = 0
        self.mic = Mic()
        self.agent = Agent(Gemini(load_key()), self, log)

        self.text = tk.Label(r, bg=BG, fg=FG, font=("Segoe UI Semibold", 12), justify="left", wraplength=round(560 * k),
                             padx=round(16 * k), pady=round(10 * k))
        self.confirm_row = tk.Frame(r, bg=KEYED)
        self.button(self.confirm_row, "Yes, do it", "#2e7d32", lambda: self.reply(True)).pack(side="left", padx=6)
        self.button(self.confirm_row, "No", "#c62828", lambda: self.reply(False)).pack(side="left", padx=6)
        self.row = tk.Frame(r, bg=KEYED)
        s = self.s = round(72 * k)
        self.cv = tk.Canvas(self.row, width=s, height=s, bg=KEYED, highlightthickness=0, cursor="hand2")
        self.cv.pack(side="left")
        self.cv.bind("<Button-1>", lambda e: self.talk())
        self.stop_b = self.button(self.row, "■ Stop", "#c62828", self.agent.stop)
        self.type_b = self.button(self.row, "Type", "#30323b", self.type_box)
        self.menu_b = self.button(self.row, "⋮", "#30323b", self.menu)
        self.type_b.pack(side="left", padx=(10, 4))
        self.menu_b.pack(side="left", padx=4)
        self.row.pack(side="bottom", pady=4)
        r.update_idletasks()
        self.hwnd = win.user32.GetAncestor(r.winfo_id(), 2)
        style = win.user32.GetWindowLongW(self.hwnd, -20)
        # Clicking the bar must not take the focus away from the app you're working in.
        win.user32.SetWindowLongW(self.hwnd, -20, style | 0x08000000 | 0x80)
        # Keep the bar out of the pictures sent to Gemini.
        win.user32.SetWindowDisplayAffinity(self.hwnd, 0x11)
        self.place()
        self.tick()
        self.keys()
        if self.agent.gemini.key:
            self.status("Tap the mic or press Ctrl+Alt+Space, then speak.", 6)
        else:
            r.after(300, self.key_box)

    def button(self, parent, label, colour, cmd):
        b = tk.Label(parent, text=label, bg=colour, fg=FG, font=("Segoe UI Semibold", 11), cursor="hand2",
                     padx=round(12 * self.k), pady=round(7 * self.k))
        b.bind("<Button-1>", lambda e: cmd())
        return b

    # -- called from the worker thread

    def status(self, s, hide=0):
        self.calls.put(lambda: self._status(s, hide))

    def idle(self):
        self.calls.put(lambda: setattr(self, "hide_at", time.time() + 12))

    def confirm(self, q):
        self.answer = queue.Queue()
        self.calls.put(lambda: self._confirm(q))
        end = time.time() + 90
        ok = False
        while time.time() < end and not self.agent.cancel.is_set():
            try:
                ok = self.answer.get(timeout=0.2)
                break
            except queue.Empty:
                pass
        self.calls.put(lambda: (self.confirm_row.pack_forget(), self.place()))
        return ok

    def own_window(self, x, y):
        r = wintypes.RECT()
        win.user32.GetWindowRect(self.hwnd, ctypes.byref(r))
        return r.left <= x <= r.right and r.top <= y <= r.bottom

    # -- on the window's thread

    def _status(self, s, hide):
        if not self.feed or self.feed[-1] != s:
            self.feed = (self.feed + [s])[-2:]
        self.text.configure(text="\n".join(self.feed))
        self.text.pack(side="top", pady=(0, 6))
        self.hide_at = time.time() + hide if hide else 0
        self.place()

    def _confirm(self, q):
        self.feed = []
        self._status(q, 0)
        self.confirm_row.pack(side="top", pady=(0, 6))
        self.place()

    def reply(self, yes):
        if self.answer:
            self.answer.put(yes)

    def place(self):
        r = self.root
        r.update_idletasks()
        w, h = r.winfo_reqwidth(), r.winfo_reqheight()
        r.geometry("%dx%d+%d+%d" % (w, h, (r.winfo_screenwidth() - w) // 2, r.winfo_screenheight() - h - round(60 * self.k)))

    def tick(self):
        while True:
            try:
                self.calls.get_nowait()()
            except queue.Empty:
                break
            except Exception as e:
                log("bar: %s" % e)
        busy, hear = self.agent.running, self.agent.listening.is_set()
        if self.hide_at and time.time() > self.hide_at and not busy and not hear:
            self.hide_at, self.feed = 0, []
            self.text.pack_forget()
            self.place()
        if busy and not self.stop_b.winfo_ismapped():
            self.stop_b.pack(side="left", padx=(10, 0), before=self.type_b)
            self.place()
        elif not busy and self.stop_b.winfo_ismapped():
            self.stop_b.pack_forget()
            self.place()
        self.draw(busy, hear)
        self.root.after(33 if busy or hear else 120, self.tick)

    def draw(self, busy, hear):
        """The liquid ring: a wobbling outline that swells with your voice."""
        c, s, t = self.cv, self.s, time.time()
        c.delete("all")
        m = s / 2
        amp = 0.03 + (0.16 * self.mic.level if hear else 0) + (0.03 if busy else 0)
        sp = 5 if busy else 2
        if not (busy or hear):
            t, amp = 0, 0.02
        for scale, colour, ph in ((0.92, "#25d0c0", 0), (0.80, "#4a5bf0" if not hear else "#7a4cf0", 1.3)):
            pts = []
            for i in range(36):
                a = i * math.tau / 36
                r = m * scale * (1 - amp * 1.3 + amp * (math.sin(a * 3 + t * sp + ph) + 0.6 * math.sin(a * 2 - t * sp * 0.7)))
                pts += [m + math.cos(a) * r, m + math.sin(a) * r]
            c.create_polygon(pts, smooth=True, fill=colour, outline="")
        u = s / 72
        w = round(3 * u)
        c.create_line(m, m - 9 * u, m, m + 1 * u, fill=FG, width=round(10 * u), capstyle="round")
        c.create_arc(m - 11 * u, m - 12 * u, m + 11 * u, m + 10 * u, start=200, extent=140, style="arc", outline=FG, width=w)
        c.create_line(m, m + 10 * u, m, m + 15 * u, fill=FG, width=w, capstyle="round")

    def keys(self):
        """Ctrl+Alt+Space talks, Ctrl+Alt+Q stops, from any app."""
        def down(v):
            return win.user32.GetAsyncKeyState(v) & 0x8000
        both = down(0x11) and down(0x12)
        now = "talk" if both and down(0x20) else "stop" if both and down(0x51) else None
        if now and now != getattr(self, "_held", None):
            self.talk() if now == "talk" else self.agent.stop()
        self._held = now
        self.root.after(50, self.keys)

    # -- talking and typing

    def talk(self):
        if self.agent.listening.is_set():
            self.mic.end.set()
            return
        if not self.agent.gemini.key:
            return self.key_box()
        self.agent.listening.set()
        self.feed = []
        self._status("Listening…", 0)
        threading.Thread(target=self._hear, daemon=True).start()

    def _hear(self):
        try:
            wav = self.mic.record()
            if not wav:
                return self.status("Didn't catch that.", 4)
            t = self.agent.gemini.transcribe(wav)
            if not t:
                return self.status("Didn't catch that.", 4)
            log("Heard: " + t)
            if t.lower().strip(" .!") in ("stop", "stop it", "cancel", "quit"):
                self.agent.stop()
                return self.status("Stopped.", 4)
            self.status("“%s”" % t)
            self.agent.start(t)
        except Exception as e:
            log("mic: %s" % e)
            self.status("Microphone or speech problem: %s" % e, 10)
        finally:
            self.agent.listening.clear()

    def box(self, title, note, secret, done):
        w = tk.Toplevel(self.root, bg=BG)
        w.title(title)
        w.attributes("-topmost", True)
        k = self.k
        tk.Label(w, text=note, bg=BG, fg=MUTED, font=("Segoe UI", 11), justify="left", wraplength=round(460 * k)).pack(
            padx=round(20 * k), pady=(round(16 * k), 8), anchor="w")
        e = tk.Entry(w, width=52, font=("Segoe UI", 12), show="•" if secret else "")
        e.pack(padx=round(20 * k), pady=6)

        def go(_=None):
            v = e.get().strip()
            w.destroy()
            if v:
                self.root.after(350, lambda: done(v))  # let the previous app get the focus back
        self.button(w, "OK", "#4a5bf0", go).pack(pady=(8, round(16 * k)))
        e.bind("<Return>", go)
        w.after(80, lambda: (w.lift(), w.focus_force(), e.focus_set()))
        return w

    def type_box(self):
        if not self.agent.gemini.key:
            return self.key_box()
        self.box("VoiceDive", "What should I do?", False, lambda v: (self._status("“%s”" % v, 0), self.agent.start(v)))

    def key_box(self):
        def done(v):
            save_key(v)
            self.agent.gemini.key = v
            self._status("Key saved. Press Ctrl+Alt+Space and speak.", 8)
        self.box("Gemini key", "Paste your free Gemini key from aistudio.google.com/apikey. It is stored encrypted on this PC only.", True, done)

    def menu(self):
        m = tk.Menu(self.root, tearoff=0)
        m.add_command(label="Change Gemini key", command=self.key_box)
        m.add_command(label="Open the log", command=lambda: os.path.exists(os.path.join(HOME, "log.txt")) and os.startfile(os.path.join(HOME, "log.txt")))
        m.add_separator()
        m.add_command(label="Quit VoiceDive " + VERSION, command=self.root.destroy)
        m.tk_popup(*self.root.winfo_pointerxy())


def main():
    win.dpi_aware()
    if "--selftest" in sys.argv:
        import vd_selftest
        sys.exit(vd_selftest.main(sys.argv[-1]))
    ctypes.windll.kernel32.CreateMutexW(None, False, "VoiceDiveWindows")
    if ctypes.windll.kernel32.GetLastError() == 183:
        return
    Bar().root.mainloop()


if __name__ == "__main__":
    main()
