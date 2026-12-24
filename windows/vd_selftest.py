"""Runs the real app code on a real Windows desktop with a scripted stand-in for Gemini."""
import json
import os
import re
import subprocess
import threading
import time
import tkinter as tk
import traceback

import vd_input as win
import vd_tools as tools
from vd_agent import Agent


class Script:
    """Answers like Gemini, from a list. An answer may be a function of the prompt."""
    key = "test"

    def __init__(self, *answers):
        self.answers, self.prompts = list(answers), []

    def ask(self, model, system, parts, wait=None, timeout=0):
        self.prompts.append(parts)
        a = self.answers.pop(0)
        return a(parts[0]["text"]) if callable(a) else a


class UI:
    def __init__(self, yes=True):
        self.said, self.asked, self.yes = [], [], yes

    def status(self, s, hide=0):
        self.said.append(s)

    def confirm(self, q):
        self.asked.append(q)
        return self.yes

    def own_window(self, x, y):
        return False

    def idle(self):
        pass


def main(out):
    os.makedirs(out, exist_ok=True)
    results = []

    def check(name, fn):
        try:
            detail = fn()
            results.append(("PASS", name, str(detail or "")))
        except Exception as e:
            results.append(("FAIL", name, "%s: %s\n%s" % (type(e).__name__, e, traceback.format_exc()[-900:])))
        try:
            win.screenshot().save(os.path.join(out, re.sub(r"\W+", "_", name) + ".png"))
        except Exception:
            pass

    # A test window that records what really arrives.
    got, ready, box = [], threading.Event(), {}

    def window():
        r = tk.Tk()
        r.title("VD target")
        w, h = win.screen_size()
        r.geometry("%dx%d+%d+%d" % (w * 6 // 10, h * 6 // 10, w // 5, h // 6))
        r.attributes("-topmost", True)
        c = tk.Canvas(r, bg="white", highlightthickness=0)
        c.pack(fill="both", expand=True)
        for ev, n in (("<Button-1>", "down"), ("<ButtonRelease-1>", "up"), ("<B1-Motion>", "move"), ("<Button-3>", "right"),
                      ("<Double-Button-1>", "double")):
            c.bind(ev, lambda e, n=n: (got.append((n, e.x_root, e.y_root)),
                                      n == "move" and c.create_oval(e.x - 3, e.y - 3, e.x + 3, e.y + 3, fill="blue")))
        c.bind("<MouseWheel>", lambda e: got.append(("wheel", e.delta, 0)))
        r.bind("<KeyPress>", lambda e: got.append(("key", e.keysym, e.char, time.time())))
        r.bind("<KeyRelease>", lambda e: got.append(("keyup", e.keysym, e.char, time.time())))
        box["root"] = r
        r.after(700, lambda: (r.focus_force(), ready.set()))
        r.after(60000, r.destroy)
        r.mainloop()

    threading.Thread(target=window, daemon=True).start()
    ready.wait(10)
    w, h = win.screen_size()

    def near(ev, x, y):
        assert abs(ev[1] - x * w / 1000) <= 2 and abs(ev[2] - y * h / 1000) <= 2, (ev, x * w / 1000, y * h / 1000)

    def mouse():
        got.clear()
        s = Script({"actions": [{"do": "click", "x": 400, "y": 400}, {"do": "right_click", "x": 600, "y": 500},
                                {"do": "drag", "x": 300, "y": 300, "x2": 650, "y2": 600, "ms": 400},
                                {"do": "drag", "points": [[400, 300], [500, 350], [450, 500], [350, 400]], "ms": 400},
                                {"do": "double_click", "x": 500, "y": 450}, {"do": "scroll", "x": 500, "y": 450, "amount": -3}],
                    "finish": True, "say": "ok"})
        r = Agent(s, UI()).loop("test the mouse")
        time.sleep(0.5)
        assert r == "ok", r
        d = [e for e in got if e[0] == "down"]
        u = [e for e in got if e[0] == "up"]
        near(d[0], 400, 400), near(d[1], 300, 300), near(u[1], 650, 600), near(d[2], 400, 300), near(u[2], 350, 400)
        near([e for e in got if e[0] == "right"][0], 600, 500), near([e for e in got if e[0] == "double"][0], 500, 450)
        assert len([e for e in got if e[0] == "wheel"]) == 3
        return "%d move events during drags, on a %dx%d screen" % (len([e for e in got if e[0] == "move"]), w, h)

    def keyboard():
        got.clear()
        s = Script({"actions": [{"do": "type", "text": "Héllo, வணக்கம்!"}, {"do": "key", "keys": "w", "ms": 700}, {"do": "key", "keys": "ctrl+shift+z"},
                                {"do": "key", "keys": "right"}, {"do": "key", "keys": "right"}], "finish": True})
        Agent(s, UI()).loop("test the keyboard")
        time.sleep(0.5)
        keys = [e for e in got if e[0] == "key"]
        text = "".join(e[2] for e in keys)
        assert "Héllo, வணக்கம்!" in text, repr(text)
        a = next(e for e in keys if e[1] == "w")
        b = next(e for e in got if e[0] == "keyup" and e[1] == "w")
        assert 0.6 < b[3] - a[3] < 1.2, b[3] - a[3]
        assert [e[1] for e in keys].count("Right") == 2 and any(e[1].lower() == "z" for e in keys)
        return "typed with accents and Tamil, held W for %.2f s" % (b[3] - a[3])

    def steering():
        ui = UI()
        s = Script(lambda p: (a.steer.put("no, use the right side"), {"actions": [{"do": "click", "x": 300, "y": 300}]})[1],
                   {"actions": [{"do": "done", "say": "changed"}]})
        a = Agent(s, ui)
        got.clear()
        r = a.loop("press the left side")
        time.sleep(0.2)
        assert r == "changed" and not [e for e in got if e[0] == "down"], got
        assert "no, use the right side" in s.prompts[1][0]["text"]

    def takeover():
        s = Script({"actions": [{"do": "move", "x": 400, "y": 400}, {"do": "wait", "ms": 900}, {"do": "click", "x": 500, "y": 500}]})
        a = Agent(s, UI())
        got.clear()
        real = a.act

        def act(do, *r):
            v = real(do, *r)
            if do == "wait":
                win.user32.SetCursorPos(30, 30)  # the owner grabs the mouse
            return v
        a.act = act
        try:
            a.loop("move things")
        except Exception as e:
            assert type(e).__name__ == "Stopped", e
        else:
            raise AssertionError("kept going")
        assert not [e for e in got if e[0] == "down"]

    def safety():
        ui = UI(yes=False)
        a = Agent(Script({"actions": [{"do": "key", "keys": "shift+delete"}]}), ui)
        a.loop("x")
        a.gemini = Script({"actions": [{"do": "open_app", "app": "Windows PowerShell"}]})
        a.loop("x")
        assert len(ui.asked) == 2, ui.asked
        assert a.risk("click", {}, {"name": "Send"}) and not a.risk("click", {}, {"name": "Save"})
        assert a.act("open_url", {"url": "file:///c:/x"}, None, w, h).startswith("failed")

    check("mouse", mouse)
    check("keyboard", keyboard)
    check("change of mind while working", steering)
    check("owner takes the mouse", takeover)
    check("asks before risky steps", safety)

    def stuck():
        calls = {"actions": [{"do": "click", "x": 990, "y": 500}]}
        r = Agent(Script(*[calls] * 12), UI()).loop("tap nothing")
        return r

    def notepad():
        p = subprocess.Popen(["notepad.exe"])
        time.sleep(3)
        try:
            box["root"].after(0, box["root"].iconify)
        except Exception:
            pass
        time.sleep(1)
        title, exe = win.foreground()
        els = win.elements()
        assert "notepad" in exe, (title, exe)
        edit = next(e for e in els if e["kind"] in ("Edit", "Document"))
        s = Script({"actions": [{"do": "click", "id": edit["id"]}, {"do": "type", "text": "VoiceDive was here.\nLine two."}], "finish": True})
        Agent(s, UI()).loop("write a note")
        time.sleep(0.5)
        import uiautomation as auto
        with auto.UIAutomationInitializerInThread():
            c = auto.ControlFromPoint(edit["x"], edit["y"])
            try:
                v = c.GetValuePattern().Value
            except Exception:
                v = c.GetTextPattern().DocumentRange.GetText(200)
        p.kill()
        assert "VoiceDive was here." in v and "Line two." in v, repr(v)
        return "%d controls seen: %s" % (len(els), ", ".join(e["name"] for e in els[:8] if e["name"]))

    check("Notepad", notepad)
    check("start menu apps", lambda: "%d apps, e.g. %s" % (len(win.start_apps()), win.find_app("paint") or win.start_apps()[:2]))

    def video():
        d = os.path.join(out, "vids")
        os.makedirs(d, exist_ok=True)
        tools.run([tools.ffmpeg(), "-y", "-f", "lavfi", "-i", "testsrc2=s=1280x720:r=30:d=12", "-f", "lavfi", "-i", "sine=440:d=12",
                   "-shortest", "-pix_fmt", "yuv420p", os.path.join(d, "holiday.mp4")])
        t = time.time()
        p, n = tools.edit_video({"clips": [{"file": "holiday", "start": 1, "end": 4}, {"file": "holiday", "start": 6, "end": 10, "speed": 2}],
                                 "title": "Hello", "shape": "vertical"}, [d], d)
        i = tools.probe(p)
        assert abs(i["seconds"] - 5) < 0.15 and (i["w"], i["h"]) == (1080, 1920) and i["audio"], i
        img, _ = tools.video_sheet(p)
        img.save(os.path.join(out, "video_sheet.png"))
        return "%s in %.1f s" % (i, time.time() - t)
    check("video cut", video)

    def blender():
        if not tools.find_blender():
            return "skipped, Blender not installed"
        code = "import bpy\nbpy.ops.mesh.primitive_monkey_add()\nbpy.context.object.name='Suzi'"
        ok, msg, f = tools.make_3d(code, "test", out, background=True)
        assert ok and os.path.exists(f), msg
        return msg
    check("Blender", blender)

    def the_bar():
        import voicedive
        voicedive.HOME = os.path.join(out, "home")
        voicedive.save_key("abc-123")
        with open(os.path.join(voicedive.HOME, "key"), "rb") as f:
            assert b"abc-123" not in f.read()
        assert voicedive.load_key() == "abc-123"
        b = voicedive.Bar()
        b.agent.running = True
        b.agent.listening.set()
        b.mic.level = 0.7
        b.status("2/5  Trimming the first clip")
        r = {}

        def snap():
            win.user32.SetWindowDisplayAffinity(b.hwnd, 0x11)
            time.sleep(0.3)
            r["hidden"] = win.screenshot()
            win.user32.SetWindowDisplayAffinity(b.hwnd, 0)
            b.root.after(500, lambda: (r.update(shown=win.screenshot()), b._confirm("Allow this?\nclick \"Send\""),
                                       b.root.after(500, lambda: (r.update(ask=win.screenshot()), b.root.destroy()))))
        b.root.after(1200, snap)
        b.root.mainloop()
        for k, v in r.items():
            v.save(os.path.join(out, "bar_%s.png" % k))
        def teal(im):
            return sum(1 for q in im.getdata() if abs(q[0] - 0x25) + abs(q[1] - 0xd0) + abs(q[2] - 0xc0) < 12)
        assert teal(r["shown"]) > 50, "the bar isn't visible"
        assert teal(r["hidden"]) == 0, "the bar shows up in the pictures sent to Gemini"
        strip = tools.Image.new("RGB", (700, 520))
        for n, k in enumerate(("shown", "ask")):
            im = r[k]
            strip.paste(im.crop((im.width // 2 - 350, im.height - 260, im.width // 2 + 350, im.height)), (0, n * 260))
        strip.save(os.path.join(out, "bar.jpg"), quality=60)
    check("the bar", the_bar)
    check("gives up when stuck", stuck)

    with open(os.path.join(out, "results.json"), "w", encoding="utf-8") as f:
        json.dump(results, f, indent=1, ensure_ascii=False)
    return int(any(r[0] == "FAIL" for r in results))
