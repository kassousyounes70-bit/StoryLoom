#!/usr/bin/env python3
"""
Karagoz Paper Puppets v2.0 — Universal Multi-Scene Paper-Cutout Renderer.
Reads a single story_v2.json with 6 modular sections:
meta, backgrounds, characters, props, effects, scenes.
"""
import argparse
import json
import math
import os
import random
import shutil
import subprocess
import sys
import tempfile
import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageFilter

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)
from audio_synth import generate_soundtrack
from audio_mixer import build_mixed_audio
from text_shaper import contains_arabic, get_text_font, shape_text
import rig_engine

BASE_HEIGHT = {"480p": 480, "720p": 720, "1080p": 1080, "4k": 2160}
CREAM_EDGE = (242, 232, 212)
GOLD_BRAD = (212, 162, 68)
GOLD_BRIGHT = (255, 226, 146)


def compute_res(orientation, quality):
    bh = BASE_HEIGHT.get(quality.lower(), 720)
    if orientation == "9:16":
        w, h = bh, int(round(bh * 16 / 9))
    elif orientation == "1:1":
        w, h = bh, bh
    else:
        w, h = int(round(bh * 16 / 9)), bh
    return w + (w % 2), h + (h % 2)


def hex_rgb(s, default=(180, 150, 90)):
    if isinstance(s, (list, tuple)) and len(s) >= 3:
        return tuple(int(c) for c in s[:3])
    if isinstance(s, str):
        v = s.lstrip("#")
        if len(v) == 6:
            return tuple(int(v[i:i+2], 16) for i in (0, 2, 4))
    return default


def clamp01(x):
    return max(0.0, min(1.0, x))


def lerp(a, b, t):
    return a + (b - a) * t


def get_font(size):
    for p in [
        r"C:\Windows\Fonts\segoeuib.ttf",
        r"C:\Windows\Fonts\arialbd.ttf",
        r"C:\Windows\Fonts\calibrib.ttf",
        "/usr/share/fonts/truetype/remy-style-packs/DMSans-Bold.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    ]:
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


def draw_shape(draw, sh, ox=0.0, oy=0.0, scale=1.0, w_ref=1.0, h_ref=1.0, normalized=False):
    st = sh.get("type", "rect")
    col = hex_rgb(sh.get("color", "#888888"))
    alpha = int(sh.get("alpha", 255))
    fill = (*col, alpha)
    border = sh.get("border", True)
    bw = max(2, int(3.0 * scale)) if not normalized else max(2, int(3.0))

    if st == "rect":
        if normalized:
            x0, y0 = ox + sh["x"] * w_ref, oy + sh["y"] * h_ref
            x1, y1 = x0 + sh["w"] * w_ref, y0 + sh["h"] * h_ref
            rad = int(sh.get("radius", 0) * h_ref)
        else:
            x0, y0 = ox + sh["x"] * scale, oy + sh["y"] * scale
            x1, y1 = x0 + sh["w"] * scale, y0 + sh["h"] * scale
            rad = int(sh.get("radius", 0) * scale)
        if border:
            draw.rounded_rectangle([x0 - bw, y0 - bw, x1 + bw, y1 + bw], radius=rad + 2, fill=(*CREAM_EDGE, alpha))
        draw.rounded_rectangle([x0, y0, x1, y1], radius=rad, fill=fill)
    elif st == "circle":
        if normalized:
            cx, cy, r = ox + sh["x"] * w_ref, oy + sh["y"] * h_ref, sh["r"] * min(w_ref, h_ref)
        else:
            cx, cy, r = ox + sh["x"] * scale, oy + sh["y"] * scale, sh["r"] * scale
        if border:
            draw.ellipse([cx - r - bw, cy - r - bw, cx + r + bw, cy + r + bw], fill=(*CREAM_EDGE, alpha))
        draw.ellipse([cx - r, cy - r, cx + r, cy + r], fill=fill)
    elif st == "oval":
        if normalized:
            cx, cy = ox + sh["x"] * w_ref, oy + sh["y"] * h_ref
            rx, ry = sh["w"] * w_ref * 0.5, sh["h"] * h_ref * 0.5
        else:
            cx, cy = ox + sh["x"] * scale, oy + sh["y"] * scale
            rx, ry = sh["w"] * scale * 0.5, sh["h"] * scale * 0.5
        if border:
            draw.ellipse([cx - rx - bw, cy - ry - bw, cx + rx + bw, cy + ry + bw], fill=(*CREAM_EDGE, alpha))
        draw.ellipse([cx - rx, cy - ry, cx + rx, cy + ry], fill=fill)
    elif st == "polygon":
        pts = [(ox + p[0] * (w_ref if normalized else scale), oy + p[1] * (h_ref if normalized else scale)) for p in sh["points"]]
        if border:
            draw.polygon(pts, fill=(*CREAM_EDGE, alpha), outline=(*CREAM_EDGE, alpha), width=bw * 2)
        draw.polygon(pts, fill=fill)
    elif st == "line":
        if normalized:
            p0 = (ox + sh["x1"] * w_ref, oy + sh["y1"] * h_ref)
            p1 = (ox + sh["x2"] * w_ref, oy + sh["y2"] * h_ref)
            lw = max(1, int(sh.get("width", 2)))
        else:
            p0 = (ox + sh["x1"] * scale, oy + sh["y1"] * scale)
            p1 = (ox + sh["x2"] * scale, oy + sh["y2"] * scale)
            lw = max(1, int(sh.get("width", 2) * scale))
        draw.line([p0, p1], fill=fill, width=lw)


def draw_brass_brad(draw, x, y, r=4.5):
    draw.ellipse([x - r, y - r, x + r, y + r], fill=(*GOLD_BRAD, 255), outline=(110, 76, 22, 255), width=1)
    draw.ellipse([x - r * 0.4, y - r * 0.4, x + r * 0.1, y + r * 0.1], fill=(*GOLD_BRIGHT, 255))


def render_part_image(shapes, size=240, scale=1.0, flip_x=False):
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    cx = cy = size / 2.0
    for sh in shapes:
        draw_shape(d, sh, ox=cx, oy=cy, scale=scale, normalized=False)
    if flip_x:
        img = img.transpose(Image.FLIP_LEFT_RIGHT)
    return img


def paste_rot(canvas, img, cx, cy, angle_deg=0.0):
    rot = img.rotate(angle_deg, resample=Image.BICUBIC, expand=True)
    alpha = rot.split()[3]
    sh_a = alpha.point(lambda v: int(v * 0.45))
    sh = Image.new("RGBA", rot.size, (6, 4, 12, 0))
    sh.putalpha(sh_a)
    sh = sh.filter(ImageFilter.GaussianBlur(3))
    px, py = int(cx - rot.width / 2), int(cy - rot.height / 2)
    canvas.alpha_composite(sh, (px + 4, py + 6))
    canvas.alpha_composite(rot, (px, py))


def interp_keyframes(kfs, frac, key, default_val):
    if not kfs:
        return default_val
    pts = [(float(k["at"]), float(k[key])) for k in kfs if key in k]
    if not pts:
        return default_val
    pts.sort()
    if frac <= pts[0][0]:
        return pts[0][1]
    if frac >= pts[-1][0]:
        return pts[-1][1]
    for i in range(len(pts) - 1):
        t0, v0 = pts[i]
        t1, v1 = pts[i + 1]
        if t0 <= frac <= t1:
            return lerp(v0, v1, (frac - t0) / max(1e-6, t1 - t0))
    return default_val


def compute_action_pose(action, t, phase):
    p = t * math.pi * 2.0 + phase
    if action == "run":
        return (math.sin(p * 1.9) * 42, -math.sin(p * 1.9) * 42, -math.sin(p * 1.9) * 46, math.sin(p * 1.9) * 46, -abs(math.sin(p * 1.9)) * 16, 10, 6)
    if action == "walk":
        return (math.sin(p * 1.1) * 26, -math.sin(p * 1.1) * 26, -math.sin(p * 1.1) * 22, math.sin(p * 1.1) * 22, -abs(math.sin(p * 1.1)) * 7, 3, 2)
    if action == "zombie_limp":
        return (math.sin(p * 0.65) * 18, -math.sin(p * 0.65) * 8, -72 + math.sin(p * 0.9) * 8, -68 - math.sin(p * 0.9) * 8, -abs(math.sin(p * 0.65)) * 6, 14 + math.sin(p * 0.65) * 5, 10)
    if action == "drive_bounce":
        return (10, 10, -42, -48, math.sin(p * 4.5) * 3.5, 2, math.sin(p * 4.5) * 1.5)
    if action == "boat_rock":
        return (5, -5, -18, 12, math.sin(p * 0.85) * 6, math.sin(p * 0.7) * 5, math.sin(p * 0.7) * 4)
    if action == "aim":
        return (4, -4, -10, -78, math.sin(p * 0.8) * 3, 2, 0)
    if action == "fall":
        return (15, -15, -50, -30, 18, 70, 20)
    if action == "wave":
        return (4, -4, 10, -135 + math.sin(p * 2.4) * 28, -abs(math.sin(p)) * 4, 0, math.sin(p) * 5)
    if action == "dance":
        return (math.sin(p) * 24, -math.sin(p) * 24, -25 + math.sin(p) * 36, 25 - math.sin(p) * 36, -abs(math.sin(p)) * 18, math.sin(p * 0.5) * 7, math.sin(p * 0.5) * 9)
    return (0, 0, -4, 4, math.sin(p * 0.7) * 2.5, 0, math.sin(p * 0.5) * 3)


def make_sky(w, h, top_rgb, bot_rgb):
    arr = np.zeros((h, w, 4), dtype=np.uint8)
    y = np.linspace(0, 1, h)[:, None]
    for c in range(3):
        arr[:, :, c] = np.clip(top_rgb[c] * (1 - y) + bot_rgb[c] * y, 0, 255).astype(np.uint8)
    arr[:, :, 3] = 255
    return Image.fromarray(arr, mode="RGBA")



def draw_karagoz_rigged_character(frame, cdef, act, ax, ay, pscale, frac, t, phase, flip_x=False):
    """Draw any rigged character (unlimited bones, parent-child pivots, fall/jump/sit, alien limbs)."""
    rdx, rdy, rrot, bones = rig_engine.resolve_character_pose(cdef, act, frac, t, phase=phase)
    ov = Image.new("RGBA", frame.size, (0, 0, 0, 0))
    od = ImageDraw.Draw(ov)
    for b in bones:
        b_ox = ax + (-b["offset_x"] if flip_x else b["offset_x"]) * pscale
        b_oy = ay + b["offset_y"] * pscale
        b_ang = b["angle_deg"]
        for sh in b["shapes"]:
            st = sh.get("type", "rect")
            col = hex_rgb(sh.get("color", "#888888"))
            if st == "rect":
                x0, y0 = float(sh.get("x", 0)), float(sh.get("y", 0))
                w0, h0 = float(sh.get("w", 20)), float(sh.get("h", 20))
                pts = [(x0, y0), (x0 + w0, y0), (x0 + w0, y0 + h0), (x0, y0 + h0)]
            elif st == "polygon":
                pts = [(float(p[0]), float(p[1])) for p in sh.get("points", [])]
            elif st == "circle":
                cx0, cy0, r0 = float(sh.get("cx", 0)), float(sh.get("cy", 0)), float(sh.get("r", 12))
                pts = [(cx0 + r0 * math.cos(a), cy0 + r0 * math.sin(a)) for a in np.linspace(0, 2 * math.pi, 14, endpoint=False)]
            elif st == "ellipse":
                cx0, cy0, rx0, ry0 = float(sh.get("cx", 0)), float(sh.get("cy", 0)), float(sh.get("rx", 16)), float(sh.get("ry", 12))
                pts = [(cx0 + rx0 * math.cos(a), cy0 + ry0 * math.sin(a)) for a in np.linspace(0, 2 * math.pi, 16, endpoint=False)]
            elif st == "line":
                p0 = rig_engine.transform_local_point(float(sh.get("x1", 0)), float(sh.get("y1", 0)), b_ox, b_oy, pscale, b_ang, flip_x=flip_x)
                p1 = rig_engine.transform_local_point(float(sh.get("x2", 20)), float(sh.get("y2", 0)), b_ox, b_oy, pscale, b_ang, flip_x=flip_x)
                od.line([p0, p1], fill=(*col, 255), width=max(1, int(float(sh.get("width", 4)) * pscale)))
                continue
            else:
                continue
            tpts = [rig_engine.transform_local_point(px, py, b_ox, b_oy, pscale, b_ang, flip_x=flip_x) for px, py in pts]
            if len(tpts) >= 3:
                od.polygon(tpts, fill=(*col, 255), outline=(*CREAM_EDGE, 230))
        if b["has_joint"]:
            draw_brass_brad(od, b_ox, b_oy, max(2.2, 3.4 * pscale))
    frame.alpha_composite(ov)

def render_v2(cfg, out_path, preview_dir=None, on_progress=None, enable_music=True, audio_dir=None):
    meta = cfg.get("meta", {})
    duration = float(meta.get("duration", 30))
    orientation = meta.get("orientation", "16:9")
    quality = meta.get("quality", "720p")
    fps = int(meta.get("fps", 30))
    mood = meta.get("music_mood", "mysterious")
    W, H = compute_res(orientation, quality)
    total_frames = int(round(duration * fps))
    ui = min(W, H) / 720.0
    font_sub = get_font(max(13, int(21 * ui)))

    backgrounds = cfg.get("backgrounds", {})
    characters = cfg.get("characters", {})
    props_def = cfg.get("props", {})
    scenes = cfg.get("scenes", [])

    # Pre-cache sky gradients & character parts
    sky_cache = {}
    for bid, b in backgrounds.items():
        sky_cache[bid] = make_sky(W, H, hex_rgb(b.get("sky_top", "#10121C")), hex_rgb(b.get("sky_bottom", "#281C26")))

    char_cache = {}
    for cid, cdef in characters.items():
        sc = float(cdef.get("scale", 1.0)) * ui * (0.95 if orientation == "16:9" else 0.78)
        parts = {}
        for pname, shapes in cdef.get("parts", {}).items():
            if isinstance(shapes, list):
                parts[pname] = render_part_image(shapes, size=max(120, int(190 * sc)), scale=sc)
        char_cache[cid] = (parts, sc)

    prop_cache = {}
    for pid, pdef in props_def.items():
        prop_cache[pid] = render_part_image(pdef.get("shapes", []), size=max(160, int(280 * ui)), scale=ui)

    rng = random.Random(2026)
    rain = [(rng.uniform(0, W), rng.uniform(0, H), rng.uniform(380, 620)) for _ in range(95)]
    embers = [(rng.uniform(0, W), rng.uniform(0, H), rng.uniform(22, 65), rng.uniform(2, 5)) for _ in range(55)]
    grain = np.random.default_rng(7).normal(0, 6.0, (H, W)).astype(np.int16)

    def find_scene(t):
        for sc in scenes:
            if float(sc["start"]) <= t < float(sc["end"]):
                return sc
        return scenes[-1] if scenes else None

    def render_frame(fi):
        t = fi / fps
        sc = find_scene(t)
        if sc is None:
            return Image.new("RGB", (W, H), (12, 10, 18))

        s_start, s_end = float(sc["start"]), float(sc["end"])
        s_dur = max(0.01, s_end - s_start)
        s_t = t - s_start
        frac = clamp01(s_t / s_dur)
        effects = set(sc.get("effects", []))

        bid = sc.get("background", next(iter(backgrounds.keys())))
        bg = backgrounds.get(bid, {})
        frame = sky_cache.get(bid, Image.new("RGBA", (W, H), (14, 12, 22, 255))).copy()
        d = ImageDraw.Draw(frame)

        ground_y = float(bg.get("ground_y", 0.78)) * H
        scroll_base = float(sc.get("scroll_speed", 0.0))

        # Camera shake
        shake_x = math.sin(t * 42) * 5 * ui if "shake" in effects else 0.0
        shake_y = math.cos(t * 38) * 4 * ui if "shake" in effects else 0.0

        # Background parallax layers
        for layer in bg.get("layers", []):
            spd = float(layer.get("scroll_speed", 0.0)) * scroll_base
            offset_x = -((s_t * spd * 180.0 * ui) % W)
            for tile in (0, W) if abs(spd) > 0.001 else (0,):
                for sh in layer.get("shapes", []):
                    draw_shape(d, sh, ox=offset_x + tile + shake_x, oy=shake_y, w_ref=W, h_ref=H, normalized=True)

        # Ground or animated waves
        g_col = hex_rgb(bg.get("ground_color", "#201C24"))
        if "waves" in effects:
            for w_idx, col_mul in [(0, 0.8), (1, 1.0), (2, 1.2)]:
                pts = [(0, H)]
                for x in range(0, W + 40, 40):
                    wy = ground_y + w_idx * 24 * ui + math.sin(x * 0.015 + t * (2.2 + w_idx * 0.5) + w_idx) * 10 * ui
                    pts.append((x, wy))
                pts.append((W, H))
                wc = tuple(min(255, int(c * col_mul)) for c in g_col)
                d.polygon(pts, fill=(*wc, 255))
        else:
            d.rectangle([0, ground_y + shake_y, W, H], fill=(*g_col, 255))
            d.line([(0, ground_y + shake_y), (W, ground_y + shake_y)], fill=(*CREAM_EDGE, 85), width=max(1, int(2 * ui)))

        # Flashlight beam effect
        if "flashlight_beam" in effects:
            beam = Image.new("RGBA", (W, H), (0, 0, 0, 0))
            bd = ImageDraw.Draw(beam)
            bx, by = W * 0.54, ground_y - 95 * ui
            bd.polygon([(bx, by), (W + 40, by - 140 * ui), (W + 40, by + 135 * ui)], fill=(255, 232, 158, 42))
            frame.alpha_composite(beam)

        # Actors (jointed Karagoz puppets)
        for idx, act in enumerate(sc.get("actors", [])):
            cid = act["character"]
            if cid not in char_cache:
                continue
            parts, pscale = char_cache[cid]
            phase = float(act.get("phase", idx * 1.3))
            action = act.get("action", "idle")
            ax = W * 0.5 + lerp(float(act.get("from_x", 0)), float(act.get("to_x", 0)), frac) * W + shake_x
            ay = ground_y - 78 * pscale + float(act.get("y_offset", 0)) * ui + shake_y
            if "boat_rock" == action:
                ay += math.sin(t * 2.1) * 8 * ui

            _cdef = characters.get(cid, {})
            _is_rigged = any(isinstance(v, dict) for v in _cdef.get("parts", {}).values()) or action in ("fall", "jump", "sit", "row")
            if _is_rigged:
                if meta.get("wires", False):
                    d.line([(ax, 0), (ax, ay - 62 * pscale)], fill=(*GOLD_BRAD, 110), width=1)
                _flip = str(act.get("facing", "right")).lower() == "left"
                draw_karagoz_rigged_character(frame, _cdef, act, ax, ay, pscale, frac, t, phase, flip_x=_flip)
                continue
            leg_l, leg_r, arm_l, arm_r, bob, t_tilt, h_tilt = compute_action_pose(action, t, phase)
            kfs = act.get("keyframes")
            if kfs:
                leg_l = interp_keyframes(kfs, frac, "leg_l", leg_l)
                leg_r = interp_keyframes(kfs, frac, "leg_r", leg_r)
                arm_l = interp_keyframes(kfs, frac, "arm_l", arm_l)
                arm_r = interp_keyframes(kfs, frac, "arm_r", arm_r)

            ay += bob * pscale
            if meta.get("wires", False):
                d.line([(ax, 0), (ax, ay - 62 * pscale)], fill=(*GOLD_BRAD, 110), width=1)

            if "leg_l" in parts:
                paste_rot(frame, parts["leg_l"], ax - 10 * pscale, ay + 40 * pscale, leg_l)
            if "leg_r" in parts:
                paste_rot(frame, parts["leg_r"], ax + 10 * pscale, ay + 40 * pscale, leg_r)
            if "torso" in parts:
                paste_rot(frame, parts["torso"], ax, ay, -t_tilt)
            if "arm_l" in parts:
                paste_rot(frame, parts["arm_l"], ax - 18 * pscale, ay - 8 * pscale, arm_l)
            if "arm_r" in parts:
                paste_rot(frame, parts["arm_r"], ax + 18 * pscale, ay - 8 * pscale, arm_r)
                if act.get("attach_prop") and act["attach_prop"] in prop_cache:
                    pr = prop_cache[act["attach_prop"]]
                    ang_rad = math.radians(arm_r + 90)
                    px = ax + 18 * pscale + math.cos(ang_rad) * 34 * pscale
                    py = ay - 8 * pscale + math.sin(ang_rad) * 34 * pscale
                    paste_rot(frame, pr, px, py, arm_r + 90)
            if "head" in parts:
                paste_rot(frame, parts["head"], ax, ay - 46 * pscale, -h_tilt)

            # Brass brad rivets on shoulder/hip joints
            bd = ImageDraw.Draw(frame)
            draw_brass_brad(bd, ax - 14 * pscale, ay - 14 * pscale, 3.6 * pscale)
            draw_brass_brad(bd, ax + 14 * pscale, ay - 14 * pscale, 3.6 * pscale)
            draw_brass_brad(bd, ax - 9 * pscale, ay + 24 * pscale, 3.4 * pscale)
            draw_brass_brad(bd, ax + 9 * pscale, ay + 24 * pscale, 3.4 * pscale)

        # Standalone props (cars, boats, etc.)
        for pr in sc.get("props", []):
            pid = pr["prop"]
            if pid not in prop_cache:
                continue
            pimg = prop_cache[pid]
            px = W * 0.5 + float(pr.get("x", 0)) * W + shake_x
            py = float(pr.get("y", 0.74)) * H + shake_y
            mot = pr.get("motion", "none")
            rot = 0.0
            if mot == "drive_bounce":
                py += math.sin(t * 22) * 3.5 * ui
            elif mot == "boat_rock":
                py += math.sin(t * 2.1) * 8 * ui
                rot = math.sin(t * 1.9) * 4.5
            paste_rot(frame, pimg, px, py, rot)

        # Atmosphere effects
        ef = Image.new("RGBA", (W, H), (0, 0, 0, 0))
        ed = ImageDraw.Draw(ef)
        if "fog" in effects:
            for fi_idx in range(3):
                fx = ((fi_idx * 420 - t * (35 + fi_idx * 12)) % (W + 400)) - 200
                ed.ellipse([fx, ground_y - 110 * ui, fx + 460 * ui, ground_y + 70 * ui], fill=(155, 165, 150, 32))
        if "rain" in effects:
            for rx, ry, rspd in rain:
                px = (rx - t * 130) % W
                py = (ry + t * rspd) % H
                ed.line([(px, py), (px - 7 * ui, py + 22 * ui)], fill=(195, 215, 235, 125), width=max(1, int(1.5 * ui)))
        if "embers" in effects:
            for ex, ey, espd, er in embers:
                px = (ex + math.sin(t * 1.8 + ey) * 20) % W
                py = (ey - t * espd) % H
                ed.ellipse([px - er, py - er, px + er, py + er], fill=(255, 162, 72, 185))
        if "lightning" in effects and (int(t * 2.2) % 9 == 0) and (t % 0.45 < 0.08):
            ed.rectangle([0, 0, W, H], fill=(235, 240, 255, 85))
        frame.alpha_composite(ef)

        # Narration subtitle strip (paper cutout)
        narr = sc.get("narration", "")
        if narr:
            tw = d.textlength(narr, font=font_sub)
            bw = min(W - 40, int(tw + 48 * ui))
            bh = int(46 * ui)
            bx0, by0 = W // 2 - bw // 2, H - bh - int(22 * ui)
            nd = ImageDraw.Draw(frame)
            nd.rounded_rectangle([bx0 - 3, by0 - 3, bx0 + bw + 3, by0 + bh + 3], radius=int(12 * ui), fill=(*CREAM_EDGE, 235))
            nd.rounded_rectangle([bx0, by0, bx0 + bw, by0 + bh], radius=int(10 * ui), fill=(22, 17, 26, 235))
            _fsub = get_text_font(max(14, int(22 * ui)), bold=True, arabic=contains_arabic(narr)) if contains_arabic(narr) else font_sub
            nd.text((W // 2, by0 + bh // 2), shape_text(narr), font=_fsub, fill=(246, 236, 214, 255), anchor="mm")

        # Transitions
        tr_in = sc.get("transition_in", "cut")
        tr_out = sc.get("transition_out", "cut")
        fade = 0.0
        if tr_in == "fade_black" and s_t < 0.9:
            fade = max(fade, 1.0 - s_t / 0.9)
        if tr_out == "fade_black" and s_end - t < 0.9:
            fade = max(fade, 1.0 - (s_end - t) / 0.9)
        if fade > 0.01:
            frame.alpha_composite(Image.new("RGBA", (W, H), (8, 6, 12, int(255 * clamp01(fade)))))

        arr = np.array(frame.convert("RGB"), dtype=np.int16)
        arr = np.clip(arr + grain[:, :, None], 0, 255).astype(np.uint8)
        return Image.fromarray(arr, mode="RGB")

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    if preview_dir:
        os.makedirs(preview_dir, exist_ok=True)
        for i, sc in enumerate(scenes):
            mid = (float(sc["start"]) + float(sc["end"])) * 0.5
            render_frame(min(total_frames - 1, int(mid * fps))).save(os.path.join(preview_dir, f"scene_{i+1}.png"))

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
    print(f"Rendered v2 {out_path} ({W}x{H} @ {fps}fps, {duration:.1f}s)")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--config", required=True)
    ap.add_argument("--output", required=True)
    ap.add_argument("--preview-dir", default=None)
    ap.add_argument("--only-previews", action="store_true")
    args = ap.parse_args()
    with open(args.config, "r", encoding="utf-8") as f:
        cfg = json.load(f)
    if args.only_previews:
        # Fast still check without encoding full video
        cfg["meta"]["duration"] = min(float(cfg["meta"].get("duration", 60)), 60.0)
        os.makedirs(args.preview_dir or ".", exist_ok=True)
    render_v2(cfg, args.output, preview_dir=args.preview_dir)


if __name__ == "__main__":
    main()
