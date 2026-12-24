"""Direct tools: jobs that are quicker and more exact than clicking through an editor.

edit_video  cuts, joins, speeds up, titles and exports with ffmpeg (originals are never changed)
video_sheet a grid of time-stamped frames, so Gemini can see a whole video at once
make_3d     Gemini writes a Blender script; it is checked, then run in Blender
"""
import ast
import glob
import os
import re
import shutil
import subprocess
import tempfile
import time

from PIL import Image, ImageDraw, ImageFont

NO_WINDOW = 0x08000000 if os.name == "nt" else 0
VIDEO_EXT = (".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v")


def ffmpeg():
    import imageio_ffmpeg
    return imageio_ffmpeg.get_ffmpeg_exe()


def run(cmd, timeout=1800, stopped=lambda: False):
    with tempfile.TemporaryFile() as log:
        p = subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=log, stderr=log, creationflags=NO_WINDOW)
        end = time.time() + timeout
        while p.poll() is None:
            if stopped() or time.time() > end:
                p.kill()
                p.wait()
                raise RuntimeError("stopped")
            time.sleep(0.1)
        log.seek(0)
        return p.returncode, log.read().decode("utf-8", "ignore")


# ------------------------------------------------------------------ video

def media_dirs():
    home = os.path.expanduser("~")
    out = []
    for base in (home, os.environ.get("OneDrive", "")):
        for d in ("Videos", "Downloads", "Desktop", "Pictures", "Documents"):
            p = os.path.join(base, d)
            if base and os.path.isdir(p) and p not in out:
                out.append(p)
    return out


def recent_videos(limit=12, dirs=None):
    found = []
    for d in dirs or media_dirs():
        depth = d.count(os.sep)
        for root, sub, files in os.walk(d):
            if root.count(os.sep) - depth >= 3:
                sub[:] = []
            for f in files:
                if f.lower().endswith(VIDEO_EXT):
                    p = os.path.join(root, f)
                    try:
                        found.append((os.path.getmtime(p), p))
                    except OSError:
                        pass
    return [p for _, p in sorted(found, reverse=True)[:limit]]


def find_video(name, dirs=None):
    if name and os.path.isfile(name):
        return name
    vids = recent_videos(500, dirs)
    if not vids:
        raise ValueError("no videos found in Videos, Downloads, Desktop, Pictures or Documents")
    q = os.path.basename(name or "").lower()
    if q in ("", "newest", "latest"):
        return vids[0]
    for p in vids:
        if os.path.basename(p).lower() == q:
            return p
    for p in vids:
        if os.path.splitext(q)[0] in os.path.basename(p).lower():
            return p
    raise ValueError("no video called '%s'" % name)


def probe(path):
    _, t = run([ffmpeg(), "-hide_banner", "-i", path], 30)
    d = re.search(r"Duration: (\d+):(\d+):([\d.]+)", t)
    s = re.search(r"Video:.*?(\d{2,5})x(\d{2,5})", t)
    if not d or not s:
        raise ValueError("can't read %s" % os.path.basename(path))
    w, h = int(s[1]), int(s[2])
    rot = re.search(r"rotation of (-?\d+)", t)
    if rot and abs(int(rot[1])) in (90, 270):
        w, h = h, w
    return {"seconds": int(d[1]) * 3600 + int(d[2]) * 60 + float(d[3]), "w": w, "h": h, "audio": "Audio:" in t}


def seconds(v):
    """12.5, "12.5" or "1:02.5" """
    if isinstance(v, str) and ":" in v:
        t = 0.0
        for part in v.split(":"):
            t = t * 60 + float(part)
        return t
    return float(v)


def font(size):
    for f in (r"C:\Windows\Fonts\seguisb.ttf", r"C:\Windows\Fonts\arialbd.ttf",
              "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"):
        if os.path.exists(f):
            return ImageFont.truetype(f, size)
    return ImageFont.load_default(size)


def out_dir(kind="Videos"):
    d = os.path.join(os.path.expanduser("~"), kind, "VoiceDive")
    os.makedirs(d, exist_ok=True)
    return d


def free_name(folder, stem, ext):
    n = 1
    while True:
        p = os.path.join(folder, "%s%s%s" % (stem, "" if n == 1 else " %d" % n, ext))
        if not os.path.exists(p):
            return p
        n += 1


def video_sheet(path, start=0.0, end=None, cells=20):
    """One picture with evenly spaced frames, each marked with its time."""
    info = probe(path)
    end = min(end or info["seconds"], info["seconds"])
    start = max(0.0, min(start, end - 0.1))
    cols, rows = 5, max(1, cells // 5)
    w = 280
    h = max(60, min(500, round(w * info["h"] / info["w"])))
    sheet = Image.new("RGB", (cols * w, rows * h), "black")
    d = ImageDraw.Draw(sheet)
    f = font(20)
    tmp = tempfile.mkdtemp()
    try:
        for k in range(cols * rows):
            t = start + (end - start) * (k + 0.5) / (cols * rows)
            p = os.path.join(tmp, "f.png")
            if os.path.exists(p):
                os.remove(p)
            run([ffmpeg(), "-ss", "%.3f" % t, "-i", path, "-frames:v", "1", "-vf", "scale=%d:%d" % (w, h), "-y", p], 60)
            if not os.path.exists(p):
                continue
            x, y = (k % cols) * w, (k // cols) * h
            with Image.open(p) as im:
                sheet.paste(im.convert("RGB"), (x, y))
            label = "%d:%04.1f" % (t // 60, t % 60)
            d.rectangle((x, y, x + 82, y + 28), fill="black")
            d.text((x + 6, y + 2), label, fill="white", font=f)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    return sheet, info


def _title_png(text, w, h, path):
    im = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    size = max(24, round(min(w, h) * 0.09))
    words, lines = text.split(), [""]
    f = font(size)
    for word in words:
        t = (lines[-1] + " " + word).strip()
        if d.textlength(t, font=f) > w * 0.86 and lines[-1]:
            lines.append(word)
        else:
            lines[-1] = t
    widest = max(d.textlength(l, font=f) for l in lines)
    if widest > w * 0.9:
        f = font(max(14, int(size * w * 0.9 / widest)))
    d.multiline_text((w / 2, h * 0.76), "\n".join(lines[:3]), font=f, fill="white", anchor="mm", align="center",
                     stroke_width=max(2, size // 14), stroke_fill=(0, 0, 0, 220))
    im.save(path)


def edit_video(a, dirs=None, folder=None, stopped=lambda: False):
    clips = a.get("clips") or [{"file": a.get("file", "")}]
    parts = []
    for c in clips[:30]:
        p = find_video(c.get("file") or a.get("file", ""), dirs)
        info = probe(p)
        s = max(0.0, seconds(c.get("start", 0) or 0))
        e = min(info["seconds"], seconds(c["end"]) if c.get("end") not in (None, "") else info["seconds"])
        if e - s < 0.05:
            raise ValueError("clip %s: end must be after start (video is %.1f s long)" % (os.path.basename(p), info["seconds"]))
        speed = float(c.get("speed") or a.get("speed") or 1)
        if not 0.25 <= speed <= 8:
            raise ValueError("speed must be between 0.25 and 8")
        parts.append((p, s, e, speed, info))
    first = parts[0][4]
    shape = str(a.get("shape") or "").lower()
    if shape in ("vertical", "reel", "9:16"):
        w, h = 1080, 1920
    elif shape in ("square", "1:1"):
        w, h = 1080, 1080
    elif shape in ("wide", "landscape", "16:9"):
        w, h = 1920, 1080
    else:
        f = min(1, 1920 / max(first["w"], first["h"]))
        w, h = int(first["w"] * f) // 2 * 2, int(first["h"] * f) // 2 * 2
    fill = str(a.get("fit", "crop")).lower() != "bars"
    cmd, graph = [ffmpeg(), "-hide_banner", "-y"], []
    for p, s, e, _, _ in parts:
        cmd += ["-ss", "%.3f" % s, "-t", "%.3f" % (e - s), "-i", p]
    total = 0.0
    for k, (p, s, e, sp, info) in enumerate(parts):
        length = (e - s) / sp
        total += length
        fit = ("scale=%d:%d:force_original_aspect_ratio=increase,crop=%d:%d" if fill else
               "scale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:-1:-1") % (w, h, w, h)
        graph.append("[%d:v]setpts=(PTS-STARTPTS)/%g,%s,fps=30,setsar=1,format=yuv420p[v%d]" % (k, sp, fit, k))
        if info["audio"] and not a.get("mute"):
            tempo, chain = sp, []
            while tempo > 2:
                chain.append("atempo=2")
                tempo /= 2
            while tempo < 0.5:
                chain.append("atempo=0.5")
                tempo *= 2
            chain.append("atempo=%g" % tempo)
            graph.append("[%d:a]asetpts=PTS-STARTPTS,%s,aresample=48000,aformat=channel_layouts=stereo,apad,atrim=0:%.3f[a%d]"
                         % (k, ",".join(chain), length, k))
        else:
            graph.append("anullsrc=r=48000:cl=stereo,atrim=0:%.3f[a%d]" % (length, k))
    graph.append("".join("[v%d][a%d]" % (k, k) for k in range(len(parts))) + "concat=n=%d:v=1:a=1[v][a]" % len(parts))
    tmp = tempfile.mkdtemp()
    try:
        v, au, n = "[v]", "[a]", len(parts)
        title = str(a.get("title") or "").strip()
        if title:
            png = os.path.join(tmp, "title.png")
            _title_png(title, w, h, png)
            cmd += ["-i", png]
            graph.append("%s[%d:v]overlay=enable='lt(t,%g)'[vt]" % (v, n, float(a.get("title_seconds") or 3)))
            v, n = "[vt]", n + 1
        if a.get("fade"):
            graph.append("%sfade=in:st=0:d=0.5,fade=out:st=%.3f:d=0.5[vf]" % (v, max(0, total - 0.5)))
            v = "[vf]"
        out = free_name(folder or out_dir(), re.sub(r'[<>:"/\\|?*]', "", str(a.get("name") or "")).strip(" .")[:60]
                        or os.path.splitext(os.path.basename(parts[0][0]))[0] + " edit", ".mp4")
        cmd += ["-filter_complex", ";".join(graph), "-map", v, "-map", au, "-c:v", "libx264", "-preset", "veryfast",
                "-crf", "20", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "160k", "-movflags", "+faststart", out]
        try:
            code, log = run(cmd, stopped=stopped)
        except RuntimeError:
            if os.path.exists(out):
                os.remove(out)
            raise
        if code:
            if os.path.exists(out):
                os.remove(out)
            raise RuntimeError("the video couldn't be made: " + log.strip().splitlines()[-1][:200])
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    return out, total


# ------------------------------------------------------------------ 3D

ALLOWED_IMPORTS = {"bpy", "bmesh", "math", "mathutils", "random"}
BANNED_NAMES = {"open", "exec", "eval", "compile", "__import__", "getattr", "setattr", "delattr", "globals", "locals",
                "vars", "input", "breakpoint", "help", "exit", "quit", "memoryview", "__builtins__", "__loader__"}
BANNED_ATTRS = {"texts", "libraries", "driver_add", "drivers", "driver", "expression", "driver_namespace", "handlers",
                "timers", "preferences", "window_manager", "save", "save_render", "save_as_mainfile", "filepath",
                "filepath_raw", "directory", "as_module", "as_pointer", "url_open", "utils", "app", "msgbus", "path",
                "script", "sound", "images", "sounds", "movieclips", "fonts", "volumes", "cache_files", "format_map"}
ALLOWED_BPY = {"ops", "data", "context"}
ALLOWED_OPS = {"mesh", "object", "curve", "surface", "transform", "material", "uv", "collection", "armature", "view3d"}


def check_blender_script(code):
    """Only modelling is allowed: no files, no internet, no other programs. Returns a reason, or None if fine."""
    try:
        tree = ast.parse(code)
    except SyntaxError as e:
        return "syntax error on line %s: %s" % (e.lineno, e.msg)
    parent = {}
    for n in ast.walk(tree):
        for c in ast.iter_child_nodes(n):
            parent[c] = n
    for n in ast.walk(tree):
        if isinstance(n, ast.Import):
            for x in n.names:
                if x.name not in ALLOWED_IMPORTS:
                    return "import of '%s' is not allowed" % x.name
                if x.name in ("bpy", "random") and x.asname:
                    return "don't rename %s" % x.name
        elif isinstance(n, ast.ImportFrom):
            if n.level or n.module not in ("math", "mathutils"):
                return "'from %s import' is not allowed" % n.module
            if any(x.name.startswith("_") for x in n.names):
                return "private names are not allowed"
        elif isinstance(n, ast.Name):
            if n.id in BANNED_NAMES or n.id.startswith("__"):
                return "'%s' is not allowed" % n.id
            if n.id == "bpy":
                p = parent.get(n)
                if not isinstance(p, ast.Attribute) or p.attr not in ALLOWED_BPY:
                    return "only bpy.ops, bpy.data and bpy.context are allowed"
                if p.attr == "ops":
                    g = parent.get(p)
                    if not isinstance(g, ast.Attribute) or g.attr not in ALLOWED_OPS:
                        return "bpy.ops may only be used for: " + ", ".join(sorted(ALLOWED_OPS))
        elif isinstance(n, ast.Attribute):
            if n.attr.startswith("_") or n.attr in BANNED_ATTRS:
                return "'.%s' is not allowed" % n.attr
        elif isinstance(n, ast.keyword) and n.arg in ("filepath", "directory"):
            return "files are not allowed"
    return None


def find_blender():
    env = os.environ.get("VD_BLENDER")
    if env and os.path.exists(env):
        return env
    hits = []
    for base in (os.environ.get("ProgramFiles", r"C:\Program Files"), os.environ.get("ProgramFiles(x86)", "")):
        if base:
            hits += glob.glob(os.path.join(base, "Blender Foundation", "*", "blender.exe"))
            hits += glob.glob(os.path.join(base, "Steam", "steamapps", "common", "Blender", "blender.exe"))
    if hits:
        def version(p):
            return [int(x) for x in re.findall(r"\d+", os.path.basename(os.path.dirname(p)))]
        return max(hits, key=version)
    return shutil.which("blender")


WRAPPER = '''import bpy, traceback
bpy.ops.object.select_all(action="SELECT")
bpy.ops.object.delete(use_global=False)
with open(%(src)r, encoding="utf-8") as f:
    code = f.read()
try:
    exec(compile(code, "model.py", "exec"), {"__name__": "__main__"})
    if bpy.context.object and bpy.context.object.mode != "OBJECT":
        bpy.ops.object.mode_set(mode="OBJECT")
    solid = [o for o in bpy.data.objects if o.type in {"MESH", "CURVE", "SURFACE", "META", "FONT"}]
    if not solid:
        raise ValueError("the script made no visible objects")
    msg = "OK %%d objects: %%s" %% (len(solid), ", ".join(o.name for o in solid[:25]))
    bpy.ops.wm.save_as_mainfile(filepath=%(blend)r)
except Exception:
    msg = "ERROR " + traceback.format_exc()[-900:]
with open(%(log)r, "w", encoding="utf-8") as f:
    f.write(msg)


def show():
    for win in bpy.context.window_manager.windows:
        for area in win.screen.areas:
            if area.type == "VIEW_3D":
                area.spaces.active.shading.type = "MATERIAL"
                region = next(r for r in area.regions if r.type == "WINDOW")
                with bpy.context.temp_override(window=win, area=area, region=region):
                    bpy.ops.object.select_all(action="DESELECT")
                    bpy.ops.view3d.view_all()


if not bpy.app.background:
    bpy.app.timers.register(show, first_interval=0.6)
'''


def make_3d(code, name="model", folder=None, stopped=lambda: False, background=False, wait=90):
    """Runs a checked script in a new Blender window. Returns (ok, message, blend file)."""
    why = check_blender_script(code)
    if why:
        return False, "script rejected: " + why, None
    exe = find_blender()
    if not exe:
        return False, "Blender isn't installed (it's free: blender.org)", None
    tmp = tempfile.mkdtemp(prefix="voicedive_")
    src, log, run_py = (os.path.join(tmp, f) for f in ("model.py", "result.txt", "run.py"))
    stem = re.sub(r'[<>:"/\\|?*]', "", name).strip(" .")[:60] or "model"
    blend = free_name(folder or out_dir("Documents"), stem, ".blend")
    with open(src, "w", encoding="utf-8") as f:
        f.write(code)
    with open(run_py, "w", encoding="utf-8") as f:
        f.write(WRAPPER % {"src": src, "log": log, "blend": blend})
    p = subprocess.Popen([exe] + (["-b"] if background else []) + ["--factory-startup", "--python", run_py],
                         stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    end = time.time() + wait
    while time.time() < end and not stopped():
        if os.path.exists(log) and os.path.getsize(log):
            time.sleep(0.2)
            with open(log, encoding="utf-8") as f:
                msg = f.read()
            ok = msg.startswith("OK")
            if not ok:
                p.kill()  # don't leave a broken, empty Blender window behind
            return ok, msg, blend if ok else None
        if p.poll() is not None:
            break
        time.sleep(0.2)
    return False, "Blender closed or didn't answer", None
