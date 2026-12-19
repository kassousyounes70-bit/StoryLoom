#!/usr/bin/env python3
"""
Storybook Pencil & Watercolour Engine (v1.0) — StoryLoom Offline Renderer
Reads the exact same 6-section story_v2.json contract as Karagoz v2.0:
meta, backgrounds, characters, props, effects, scenes.
"""
import math
import os
import random
import shutil
import subprocess
import sys
import tempfile
import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)
from audio_synth import generate_soundtrack
from audio_mixer import build_mixed_audio
from text_shaper import contains_arabic, get_text_font, shape_text
import rig_engine

BASE_HEIGHT = {"480p": 480, "720p": 720, "1080p": 1080, "4k": 2160}


def compute_res(orientation, quality):
    h = BASE_HEIGHT.get(str(quality).lower(), 720)
    if str(orientation) == "9:16":
        w = int(round(h * 9 / 16 / 2) * 2)
        return w, h
    w = int(round(h * 16 / 9 / 2) * 2)
    return w, h


def hex_rgb(s, default=(180, 150, 110)):
    if not s:
        return default
    s = str(s).strip().lstrip("#")
    if len(s) == 3:
        s = "".join(c * 2 for c in s)
    try:
        return (int(s[0:2], 16), int(s[2:4], 16), int(s[4:6], 16))
    except Exception:
        return default


def clamp01(x):
    return 0.0 if x < 0.0 else (1.0 if x > 1.0 else x)


def smoothstep(a, b, x):
    t = clamp01((x - a) / max(1e-6, (b - a)))
    return t * t * (3.0 - 2.0 * t)


def lerp(a, b, t):
    return a + (b - a) * t


def get_font(size, italic=False):
    candidates = [
        r"C:\Windows\Fonts\georgiai.ttf" if italic else r"C:\Windows\Fonts\georgia.ttf",
        r"C:\Windows\Fonts\segoeuib.ttf",
        r"C:\Windows\Fonts\arialbd.ttf",
        "/usr/share/fonts/truetype/remy-style-packs/EBGaramond-Italic.ttf" if italic else "/usr/share/fonts/truetype/remy-style-packs/CormorantGaramond-Bold.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf",
    ]
    for p in candidates:
        if os.path.exists(p):
            try:
                return ImageFont.truetype(p, size)
            except Exception:
                pass
    return ImageFont.load_default()


def find_ffmpeg():
    exe_dir = os.path.dirname(os.path.abspath(sys.executable if getattr(sys, "frozen", False) else __file__))
    for cand in [
        os.path.join(exe_dir, "ffmpeg.exe"),
        os.path.join(exe_dir, "ffmpeg"),
        shutil.which("ffmpeg"),
    ]:
        if cand and os.path.exists(cand):
            return cand
    raise RuntimeError("لم يتم العثور على FFmpeg. ضع ملف ffmpeg.exe بجانب البرنامج أو ثبّته في النظام.")


def make_paper_texture(w, h, paper_rgb, seed=42):
    rng = np.random.default_rng(seed)
    base = np.zeros((h, w, 3), dtype=np.float32)
    base[:, :, 0], base[:, :, 1], base[:, :, 2] = paper_rgb
    fine = rng.normal(0.0, 3.8, (h, w))
    lh, lw = max(8, h // 18), max(8, w // 18)
    coarse_s = rng.normal(0.0, 4.8, (lh, lw)).astype(np.float32)
    coarse_i = Image.fromarray(np.clip(coarse_s + 128, 0, 255).astype(np.uint8)).resize((w, h), Image.BICUBIC)
    coarse = np.asarray(coarse_i, dtype=np.float32) - 128.0
    arr = np.clip(base + (fine + coarse * 0.6)[:, :, None], 0, 255)
    yy, xx = np.mgrid[0:h, 0:w]
    nx = (xx - w * 0.5) / (w * 0.5)
    ny = (yy - h * 0.5) / (h * 0.5)
    vig = np.clip(nx * nx * 0.85 + ny * ny * 1.15 - 0.36, 0.0, 1.0) ** 1.6
    arr[:, :, 0] -= vig * 22.0
    arr[:, :, 1] -= vig * 26.0
    arr[:, :, 2] -= vig * 32.0
    return Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8), "RGB").convert("RGBA")


def wobble_pts(pts, seed, amp=1.6, seg_len=14.0, closed=False):
    rng = random.Random(seed)
    out = []
    n = len(pts)
    limit = n if closed else n - 1
    for i in range(limit):
        x0, y0 = pts[i]
        x1, y1 = pts[(i + 1) % n]
        dx, dy = x1 - x0, y1 - y0
        dist = math.hypot(dx, dy)
        steps = max(1, int(dist / seg_len))
        nx, ny = (-dy / max(dist, 1e-4), dx / max(dist, 1e-4))
        for s in range(steps):
            t = s / steps
            j = rng.uniform(-amp, amp)
            out.append((x0 + dx * t + nx * j, y0 + dy * t + ny * j))
    if not closed and n > 0:
        out.append(pts[-1])
    elif closed and out:
        out.append(out[0])
    return out


def pencil_line(draw, pts, seed, ink_rgb, alpha=215, width=2, amp=1.5, closed=False, prog=1.0, double_pass=True):
    if prog <= 0.01 or len(pts) < 2:
        return
    wp = wobble_pts(pts, seed, amp=amp, closed=closed)
    k = max(2, int(len(wp) * clamp01(prog)))
    draw.line(wp[:k], fill=ink_rgb + (int(alpha),), width=width, joint="curve")
    if double_pass:
        wp2 = wobble_pts(pts, seed + 7919, amp=amp * 1.2, closed=closed)
        k2 = max(2, int(len(wp2) * clamp01(prog)))
        soft = tuple(min(255, int(c * 1.45 + 30)) for c in ink_rgb)
        draw.line(wp2[:k2], fill=soft + (int(alpha * 0.4),), width=max(1, width - 1), joint="curve")


def draw_hatch(draw, poly, seed, ink_rgb, spacing=10, angle_deg=-38, alpha=58, max_lines=22):
    if len(poly) < 3:
        return
    xs = [p[0] for p in poly]
    ys = [p[1] for p in poly]
    cx, cy = (min(xs) + max(xs)) * 0.5, (min(ys) + max(ys)) * 0.5
    diag = math.hypot(max(xs) - min(xs), max(ys) - min(ys)) * 0.65
    ang = math.radians(angle_deg)
    dx, dy = math.cos(ang), math.sin(ang)
    nx, ny = -dy, dx
    rng = random.Random(seed)

    def inside(px, py):
        c = False
        j = len(poly) - 1
        for i in range(len(poly)):
            xi, yi = poly[i]
            xj, yj = poly[j]
            if ((yi > py) != (yj > py)) and (px < (xj - xi) * (py - yi) / ((yj - yi) or 1e-6) + xi):
                c = not c
            j = i
        return c

    off = -diag
    cnt = 0
    while off <= diag and cnt < max_lines:
        ox, oy = cx + nx * off, cy + ny * off
        hits = []
        prev_in = False
        for s in range(25):
            u = -diag + 2.0 * diag * (s / 24.0)
            px, py = ox + dx * u, oy + dy * u
            cur = inside(px, py)
            if cur != prev_in:
                hits.append((px, py))
            prev_in = cur
        if len(hits) >= 2:
            draw.line([hits[0], hits[-1]], fill=ink_rgb + (int(alpha * rng.uniform(0.7, 1.1)),), width=1)
            cnt += 1
        off += spacing + rng.uniform(-1.0, 1.4)


def shape_to_poly(sh, ox, oy, scale, w_ref=1.0, h_ref=1.0, normalized=False):
    st = sh.get("type", "rect")
    if normalized:
        sx = lambda v: ox + v * w_ref
        sy = lambda v: oy + v * h_ref
        sr = lambda v: v * min(w_ref, h_ref)
    else:
        sx = lambda v: ox + v * scale
        sy = lambda v: oy + v * scale
        sr = lambda v: v * scale

    if st == "rect":
        x0 = sx(sh.get("x", 0))
        y0 = sy(sh.get("y", 0))
        x1 = x0 + (sh.get("w", 40) * (w_ref if normalized else scale))
        y1 = y0 + (sh.get("h", 40) * (h_ref if normalized else scale))
        return [(x0, y0), (x1, y0), (x1, y1), (x0, y1)], True
    if st == "polygon":
        pts = [(sx(p[0]), sy(p[1])) for p in sh.get("points", [])]
        return pts, True
    if st == "circle":
        cx, cy = sx(sh.get("cx", 0)), sy(sh.get("cy", 0))
        r = sr(sh.get("r", 15))
        return [(cx + r * math.cos(a), cy + r * math.sin(a)) for a in np.linspace(0, 2 * math.pi, 16, endpoint=False)], True
    if st == "ellipse":
        cx, cy = sx(sh.get("cx", 0)), sy(sh.get("cy", 0))
        rx = sh.get("rx", 20) * (w_ref if normalized else scale)
        ry = sh.get("ry", 15) * (h_ref if normalized else scale)
        return [(cx + rx * math.cos(a), cy + ry * math.sin(a)) for a in np.linspace(0, 2 * math.pi, 18, endpoint=False)], True
    if st == "line":
        return [(sx(sh.get("x1", 0)), sy(sh.get("y1", 0))), (sx(sh.get("x2", 20)), sy(sh.get("y2", 0)))], False
    return [], False


def make_sky_wash(w, h, top_rgb, bot_rgb):
    yy = np.linspace(0, 1, h)[:, None]
    t = np.clip(yy / 0.72, 0.0, 1.0)
    top = np.array(top_rgb, dtype=np.float32)
    bot = np.array(bot_rgb, dtype=np.float32)
    rgb = top * (1.0 - t[:, :, None]) + bot * t[:, :, None]
    alpha = np.clip((0.76 - yy) * 3.2, 0.0, 1.0) * 145.0
    return Image.fromarray(np.dstack([np.broadcast_to(np.clip(rgb, 0, 255), (h, w, 3)), np.broadcast_to(alpha, (h, w))]).astype(np.uint8), "RGBA")


def draw_shapes_storybook(frame, ink_draw, shapes, ox, oy, scale, ink_rgb, boil_seed,
                          w_ref=1.0, h_ref=1.0, normalized=False, default_color=(150, 160, 130),
                          alpha_mul=1.0, hatch_default=False, prog=1.0, flip_x=False, angle_deg=0.0):
    for idx, sh in enumerate(shapes):
        col = hex_rgb(sh.get("color"), default_color)
        poly, closed = shape_to_poly(sh, ox, oy, scale, w_ref=w_ref, h_ref=h_ref, normalized=normalized)
        if flip_x and not normalized:
            poly = [(ox - (px - ox), py) for px, py in poly]
        if abs(angle_deg) > 0.05 and not normalized:
            ang_r = math.radians(-angle_deg if flip_x else angle_deg)
            ca, sa = math.cos(ang_r), math.sin(ang_r)
            poly = [(ox + (px - ox) * ca - (py - oy) * sa, oy + (px - ox) * sa + (py - oy) * ca) for px, py in poly]
        if len(poly) < 2:
            continue

        if closed:
            opaque = bool(sh.get("opaque", False))
            alp = int((235 if opaque else 165) * alpha_mul)
            ink_draw.polygon(poly, fill=col + (alp,))
            if sh.get("hatch", hatch_default) and prog > 0.55:
                draw_hatch(ink_draw, poly, boil_seed + idx * 17, ink_rgb, spacing=11, alpha=52, max_lines=16)
            if not sh.get("no_outline", False):
                pencil_line(ink_draw, poly, boil_seed + idx * 31, ink_rgb, alpha=210, width=2, amp=1.4, closed=True, prog=prog, double_pass=not normalized)
            if sh.get("glow", False):
                cx = sum(p[0] for p in poly) / len(poly)
                cy = sum(p[1] for p in poly) / len(poly)
                bloom = Image.new("RGBA", frame.size, (0, 0, 0, 0))
                bd = ImageDraw.Draw(bloom)
                rr = 56 * scale
                bd.ellipse([cx - rr, cy - rr, cx + rr, cy + rr], fill=col + (95,))
                frame = Image.alpha_composite(frame, bloom.filter(ImageFilter.GaussianBlur(radius=16)))
        else:
            lw = max(1, int(sh.get("width", 2) * scale))
            pencil_line(ink_draw, poly, boil_seed + idx * 31, col, alpha=220, width=lw, amp=1.1, closed=False, prog=prog)
    return frame


def render_storybook_pencil(cfg, out_path, on_progress=None, enable_music=True, audio_dir=None):
    meta = cfg.get("meta", {})
    W, H = compute_res(meta.get("orientation", "16:9"), meta.get("quality", "720p"))
    fps = max(15, min(30, int(meta.get("fps", 30))))
    duration = max(3.0, min(120.0, float(meta.get("duration", 20.0))))
    total_frames = int(round(duration * fps))
    ui = min(W, H) / 720.0

    paper_rgb = hex_rgb(meta.get("paper_color"), (246, 239, 224))
    ink_rgb = hex_rgb(meta.get("ink_color"), (52, 45, 42))
    mood = str(meta.get("music_mood", "calm"))
    use_boil = bool(meta.get("line_boil", True))

    backgrounds = cfg.get("backgrounds", {})
    characters = cfg.get("characters", {})
    props_def = cfg.get("props", {})
    effects_def = cfg.get("effects", {})
    scenes = cfg.get("scenes", [])
    if not scenes:
        raise ValueError("ملف story_v2.json يجب أن يحتوي على مشهد واحد على الأقل داخل scenes.")

    paper_img = make_paper_texture(W, H, paper_rgb, seed=42)
    title_font = get_font(int(36 * ui), italic=False)
    cap_font = get_font(int(24 * ui), italic=True)

    # Precompute sky washes per background
    sky_cache = {}
    for bg_id, bg in backgrounds.items():
        sky_cache[bg_id] = make_sky_wash(W, H, hex_rgb(bg.get("sky_top"), (148, 178, 196)), hex_rgb(bg.get("sky_bottom"), (244, 206, 148)))

    rng_fx = random.Random(19)
    motes = [(rng_fx.uniform(0, W), rng_fx.uniform(H * 0.15, H * 0.85), rng_fx.uniform(0, 6.28), rng_fx.uniform(1.6, 3.2)) for _ in range(26)]
    rain_drops = [(rng_fx.uniform(0, W), rng_fx.uniform(0, H), rng_fx.uniform(14, 28)) for _ in range(85)]

    def find_scene(t):
        for sc in scenes:
            if float(sc.get("start", 0)) <= t < float(sc.get("end", duration)):
                return sc
        return scenes[-1]

    def render_frame(fi):
        t = fi / fps
        sc = find_scene(t)
        s0 = float(sc.get("start", 0))
        s1 = float(sc.get("end", duration))
        local_t = max(0.0, t - s0)
        scene_len = max(0.1, s1 - s0)
        frac = clamp01(local_t / scene_len)

        boil_seed = ((fi // 4) * 97) if use_boil else 100
        trans = str(sc.get("transition_in", "fade"))
        draw_prog = smoothstep(0.0, 1.8, local_t) if trans == "draw_on" else 1.0
        fade_in = smoothstep(0.0, 0.7, local_t) if trans == "fade" else 1.0

        frame = paper_img.copy()
        bg_id = sc.get("background", "")
        bg = backgrounds.get(bg_id, {})
        if bg_id in sky_cache:
            frame = Image.alpha_composite(frame, sky_cache[bg_id])

        # Background layers with parallax scroll
        scroll_spd = float(sc.get("scroll_speed", 0.0))
        bg_ink = Image.new("RGBA", (W, H), (0, 0, 0, 0))
        bd_ink = ImageDraw.Draw(bg_ink)
        for li, lyr in enumerate(bg.get("layers", [])):
            par = float(lyr.get("parallax", 0.3))
            ox = -((local_t * scroll_spd * par) % W)
            col = hex_rgb(lyr.get("color"), (152, 168, 128))
            alp = float(lyr.get("alpha", 0.58))
            hatch = bool(lyr.get("hatch", False))
            shapes = lyr.get("shapes", [])
            for wrap in (0, W) if scroll_spd > 0.1 else (0,):
                frame = draw_shapes_storybook(
                    frame, bd_ink, shapes, ox + wrap, 0.0, ui, ink_rgb,
                    boil_seed + li * 53, w_ref=W, h_ref=H, normalized=True,
                    default_color=col, alpha_mul=alp, hatch_default=hatch, prog=draw_prog,
                )
        frame = Image.alpha_composite(frame, bg_ink)

        # Active effects (sunbeam behind props/chars)
        active_fx = [effects_def[k] for k in sc.get("effects", []) if k in effects_def]
        for fx in active_fx:
            ft = fx.get("type", "")
            fc = hex_rgb(fx.get("color"), (252, 224, 152))
            fi_int = float(fx.get("intensity", 0.6))
            if ft == "sunbeam":
                sun = Image.new("RGBA", (W, H), (0, 0, 0, 0))
                sd = ImageDraw.Draw(sun)
                sd.ellipse([W * 0.52, H * 0.16, W * 0.88, H * 0.68], fill=fc + (int(115 * fi_int),))
                frame = Image.alpha_composite(frame, sun.filter(ImageFilter.GaussianBlur(radius=42)))

        # Props
        mid_ink = Image.new("RGBA", (W, H), (0, 0, 0, 0))
        md = ImageDraw.Draw(mid_ink)
        for pi, pr in enumerate(sc.get("props", [])):
            pdef = props_def.get(pr.get("id", ""), {})
            px = float(pr.get("x", 0.5)) * W
            py = float(pr.get("y", 0.65)) * H
            ps = float(pr.get("scale", 1.0)) * ui
            if pr.get("bob", False):
                py += math.sin(t * 2.2 + pi) * 7.0 * ui
            frame = draw_shapes_storybook(
                frame, md, pdef.get("shapes", []), px, py, ps, ink_rgb,
                boil_seed + 300 + pi * 41, default_color=(168, 138, 110), prog=draw_prog,
            )

        # Characters with walking/idle/row motion + attached prop
        for ci, ch in enumerate(sc.get("characters", [])):
            cdef = characters.get(ch.get("id", ""), {})
            x0 = float(ch.get("x", 0.3)) * W
            y0 = float(ch.get("y", 0.68)) * H
            x1 = float(ch.get("move_to_x", ch.get("x", 0.3))) * W
            y1 = float(ch.get("move_to_y", ch.get("y", 0.68))) * H
            cx = lerp(x0, x1, smoothstep(0.05, 0.95, frac))
            cy = lerp(y0, y1, smoothstep(0.05, 0.95, frac))
            cs = float(ch.get("scale", 1.0)) * float(cdef.get("scale", 1.0)) * ui
            flip_x = str(ch.get("facing", "right")).lower() == "left"
            action = str(ch.get("action", "idle")).lower()

            parts_raw = cdef.get("parts", {})
            has_custom_rig = any(isinstance(v, dict) for v in parts_raw.values())
            rdx, rdy, rrot, bones = rig_engine.resolve_character_pose(cdef, ch, frac, t, phase=ci * 1.1)
            bob = -rdy * cs
            has_legs = any("leg" in k.lower() for k in parts_raw.keys())
            if not has_legs and action in ("walk", "run", "limp"):
                spd = 8.5 if action == "run" else (4.0 if action == "limp" else 5.8)
                stride = math.sin(t * spd) * 15.0 * cs
                hip_y = cy + 22 * cs - bob
                foot_y = cy + 56 * cs
                pencil_line(md, [(cx, hip_y), (cx - stride, foot_y)], boil_seed + 701 + ci, ink_rgb, 225, max(2, int(3 * cs)), 0.9, prog=draw_prog)
                pencil_line(md, [(cx, hip_y), (cx + stride, foot_y)], boil_seed + 702 + ci, ink_rgb, 235, max(2, int(3 * cs)), 0.9, prog=draw_prog)

            for b in bones:
                b_ox = cx + (-b["offset_x"] if flip_x else b["offset_x"]) * cs
                b_oy = cy + b["offset_y"] * cs
                frame = draw_shapes_storybook(
                    frame, md, b["shapes"], b_ox, b_oy, cs, ink_rgb,
                    boil_seed + 800 + ci * 29 + (sum(ord(c) for c in b["name"]) % 97),
                    default_color=(214, 152, 82), prog=draw_prog, flip_x=flip_x,
                    angle_deg=b["angle_deg"] if (has_custom_rig or abs(b["angle_deg"]) > 0.1) else 0.0,
                )

            ap_id = ch.get("attached_prop")
            if ap_id and ap_id in props_def:
                dir_s = -1.0 if flip_x else 1.0
                hx = cx + dir_s * 32 * cs
                hy = cy - 4 * cs - bob
                pencil_line(md, [(cx + dir_s * 12 * cs, cy - 14 * cs - bob), (hx, hy)], boil_seed + 860 + ci, ink_rgb, 225, max(2, int(2.5 * cs)), 0.8, prog=draw_prog)
                frame = draw_shapes_storybook(
                    frame, md, props_def[ap_id].get("shapes", []), hx, hy + 10 * cs, cs * 0.95, ink_rgb,
                    boil_seed + 880 + ci, default_color=(255, 218, 118), prog=draw_prog,
                )

        frame = Image.alpha_composite(frame, mid_ink)

        # Foreground atmospheric effects
        fx_img = Image.new("RGBA", (W, H), (0, 0, 0, 0))
        fd = ImageDraw.Draw(fx_img)
        for fx in active_fx:
            ft = fx.get("type", "")
            fc = hex_rgb(fx.get("color"), (255, 238, 178))
            fi_int = float(fx.get("intensity", 0.6))
            if ft == "fireflies":
                for mx, my, mp, mr in motes:
                    fx_x = (mx + math.sin(t * 0.7 + mp) * 20) % W
                    fx_y = my - math.cos(t * 0.55 + mp) * 14
                    alp = int((100 + 80 * math.sin(t * 2.6 + mp)) * fi_int)
                    fd.ellipse([fx_x - mr * ui, fx_y - mr * ui, fx_x + mr * ui, fx_y + mr * ui], fill=fc + (alp,))
            elif ft == "rain":
                for rx, ry, rlen in rain_drops:
                    ry_c = (ry + t * 520 * ui) % H
                    rx_c = (rx - t * 90 * ui) % W
                    fd.line([(rx_c, ry_c), (rx_c - 6 * ui, ry_c + rlen * ui)], fill=fc + (int(110 * fi_int),), width=max(1, int(1.5 * ui)))
            elif ft == "fog":
                fog = Image.new("RGBA", (W, H), (0, 0, 0, 0))
                fgd = ImageDraw.Draw(fog)
                fgd.rectangle([0, int(H * 0.58), W, H], fill=fc + (int(82 * fi_int),))
                frame = Image.alpha_composite(frame, fog.filter(ImageFilter.GaussianBlur(radius=30)))
            elif ft == "waves":
                for wy_off in range(3):
                    wy = H * (0.72 + wy_off * 0.08)
                    wpts = [(x, wy + math.sin(x * 0.02 + t * 2.4 + wy_off) * 7 * ui) for x in range(0, W + 40, 40)]
                    pencil_line(fd, wpts, boil_seed + 910 + wy_off, fc, alpha=int(150 * fi_int), width=2, amp=0.9, double_pass=False)

        # Inner storybook pencil page border
        pencil_line(fd, [(28 * ui, 24 * ui), (W - 28 * ui, 24 * ui), (W - 28 * ui, H - 24 * ui), (28 * ui, H - 24 * ui)], boil_seed + 960, ink_rgb, alpha=88, width=1, amp=1.1, closed=True, double_pass=False)
        frame = Image.alpha_composite(frame, fx_img)

        # Soft caption narration / title
        nar = str(sc.get("narration", "")).strip()
        if nar:
            cap_wash = Image.new("RGBA", (W, H), (0, 0, 0, 0))
            cwd = ImageDraw.Draw(cap_wash)
            cwd.rectangle([0, int(H * 0.84), W, H], fill=paper_rgb + (125,))
            frame = Image.alpha_composite(frame, cap_wash.filter(ImageFilter.GaussianBlur(radius=18)))
            cap = Image.new("RGBA", (W, H), (0, 0, 0, 0))
            cd = ImageDraw.Draw(cap)
            _snar = shape_text(nar)
            _cf = get_text_font(int(24 * ui), bold=True, arabic=True) if contains_arabic(nar) else cap_font
            bb = cd.textbbox((0, 0), _snar, font=_cf)
            tw = bb[2] - bb[0]
            cd.text((W // 2 - tw // 2, int(H * 0.89)), _snar, font=_cf, fill=ink_rgb + (235,))
            frame = Image.alpha_composite(frame, cap)
        elif local_t < 2.8 and sc is scenes[0]:
            title_t = str(meta.get("title", "")).strip()
            if title_t:
                ta = smoothstep(0.0, 0.7, local_t) * (1.0 - smoothstep(2.0, 2.8, local_t))
                cap = Image.new("RGBA", (W, H), (0, 0, 0, 0))
                cd = ImageDraw.Draw(cap)
                _st = shape_text(title_t)
                _tf = get_text_font(int(36 * ui), bold=True, arabic=True) if contains_arabic(title_t) else title_font
                bb = cd.textbbox((0, 0), _st, font=_tf)
                cd.text((W // 2 - (bb[2] - bb[0]) // 2, int(H * 0.12)), _st, font=_tf, fill=ink_rgb + (int(235 * ta),))
                frame = Image.alpha_composite(frame, cap)

        if fade_in < 0.999:
            frame = Image.blend(paper_img, frame, fade_in)

        return frame.convert("RGB")

    ffmpeg_bin = find_ffmpeg()
    cfg_audio = cfg.get("audio", [])
    has_custom_audio = isinstance(cfg_audio, list) and len(cfg_audio) > 0
    music_default = False if has_custom_audio else True
    music_on = enable_music and bool(meta.get("music", music_default))
    with tempfile.TemporaryDirectory() as tmpd:
        final_wav = None
        if music_on or has_custom_audio:
            base_wav = None
            if music_on:
                base_wav = os.path.join(tmpd, "music.wav")
                if on_progress:
                    on_progress(2, "جارٍ توليد الموسيقى الخلفية...")
                generate_soundtrack(base_wav, duration, mood=mood)
            if has_custom_audio:
                mixed_wav = os.path.join(tmpd, "mixed.wav")
                if on_progress:
                    on_progress(3, "جارٍ دمج ملفات الصوت المتعددة...")
                ok, _warns = build_mixed_audio(ffmpeg_bin, mixed_wav, duration, cfg_audio, audio_dir=audio_dir, base_music_wav=base_wav)
                final_wav = mixed_wav if ok else base_wav
            else:
                final_wav = base_wav

        if final_wav and os.path.exists(final_wav):
            cmd = [ffmpeg_bin, "-y", "-f", "rawvideo", "-vcodec", "rawvideo", "-s", f"{W}x{H}", "-pix_fmt", "rgb24", "-r", str(fps), "-i", "-", "-i", final_wav, "-c:v", "libx264", "-preset", "medium", "-crf", "20", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "192k", "-shortest", "-movflags", "+faststart", out_path]
        else:
            cmd = [ffmpeg_bin, "-y", "-f", "rawvideo", "-vcodec", "rawvideo", "-s", f"{W}x{H}", "-pix_fmt", "rgb24", "-r", str(fps), "-i", "-", "-c:v", "libx264", "-preset", "medium", "-crf", "20", "-pix_fmt", "yuv420p", "-movflags", "+faststart", out_path]
        creationflags = 0x08000000 if os.name == "nt" else 0
        proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stderr=subprocess.PIPE, creationflags=creationflags)
        for fi in range(total_frames):
            proc.stdin.write(render_frame(fi).tobytes())
            if on_progress and (fi % max(1, total_frames // 50) == 0 or fi == total_frames - 1):
                pct = 5 + int((fi + 1) / max(1, total_frames) * 93)
                on_progress(pct, f"جارٍ رسم الإطار {fi + 1} / {total_frames}...")
        proc.stdin.close()
        err = proc.stderr.read()
        proc.wait()
        if proc.returncode != 0:
            raise RuntimeError(err.decode("utf-8", errors="ignore")[-1500:])
    if on_progress:
        on_progress(100, "تم إنشاء الفيديو بنجاح!")
