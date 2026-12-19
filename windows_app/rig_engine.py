#!/usr/bin/env python3
"""
Universal Hierarchical Rigging Engine (`rig_engine.py`) for StoryLoom.
Shared by ALL styles (Karagoz Paper Puppets, Storybook Pencil, and future styles).

Supports:
- Any number of custom named parts (human limbs, tails, wings, alien 3rd arm, tentacles)
- Parent -> child bone hierarchy with true joint `pivot` coordinates
- Built-in actions: idle, walk, run, limp, wave, sit, jump, fall, row
- Per-part `keyframes` overriding or layering on top of any action
- Full backward compatibility with flat `parts.<name> = [shapes...]` JSON
"""
import math


def clamp01(x):
    return 0.0 if x < 0.0 else (1.0 if x > 1.0 else x)


def lerp(a, b, t):
    return a + (b - a) * t


def smoothstep(t):
    u = clamp01(t)
    return u * u * (3.0 - 2.0 * u)


def rotate_vec(dx, dy, angle_deg):
    a = math.radians(angle_deg)
    ca, sa = math.cos(a), math.sin(a)
    return dx * ca - dy * sa, dx * sa + dy * ca


def normalize_part_spec(name, raw):
    """Accept either legacy `[shape, ...]` list or rigged `{parent, pivot, z, rot, shapes}` dict."""
    if isinstance(raw, list):
        return {
            "name": name,
            "parent": None,
            "pivot": (0.0, 0.0),
            "z": 0,
            "base_rot": 0.0,
            "shapes": raw,
        }
    if isinstance(raw, dict):
        piv = raw.get("pivot", [0.0, 0.0])
        if isinstance(piv, (list, tuple)) and len(piv) >= 2:
            pivot = (float(piv[0]), float(piv[1]))
        else:
            pivot = (0.0, 0.0)
        return {
            "name": name,
            "parent": raw.get("parent") or None,
            "pivot": pivot,
            "z": int(raw.get("z", 0)),
            "base_rot": float(raw.get("rot", 0.0)),
            "shapes": raw.get("shapes", []),
        }
    return {
        "name": name,
        "parent": None,
        "pivot": (0.0, 0.0),
        "z": 0,
        "base_rot": 0.0,
        "shapes": [],
    }


def _preset_action_pose(action, t, frac, phase, part_names):
    """Return `(root_dx, root_dy, root_rot, part_rots_dict, part_offsets_dict)`."""
    act = str(action or "idle").lower().strip()
    p_rot = {}
    p_off = {}
    rdx, rdy, rrot = 0.0, 0.0, 0.0

    if act == "walk":
        s = math.sin(t * 6.0 + phase)
        rdy = -abs(math.cos(t * 6.0 + phase)) * 5.0
        p_rot["leg_left"] = s * 24.0
        p_rot["leg_right"] = -s * 24.0
        p_rot["arm_left"] = -s * 22.0
        p_rot["arm_right"] = s * 22.0
        p_rot["head"] = math.sin(t * 3.0 + phase) * 3.0
        rrot = s * 2.5
    elif act == "run":
        s = math.sin(t * 10.5 + phase)
        rdy = -abs(math.cos(t * 10.5 + phase)) * 12.0
        rrot = 10.0 + s * 4.0
        p_rot["leg_left"] = s * 42.0
        p_rot["leg_right"] = -s * 42.0
        p_rot["arm_left"] = -s * 40.0
        p_rot["arm_right"] = s * 40.0
        p_rot["head"] = -6.0
    elif act == "limp":
        s = math.sin(t * 4.2 + phase)
        rdy = max(0.0, s) * 8.0
        rrot = 6.0 + max(0.0, s) * 9.0
        p_rot["leg_left"] = s * 16.0
        p_rot["leg_right"] = max(-8.0, -s * 24.0)
        p_rot["arm_left"] = -s * 14.0
        p_rot["arm_right"] = 18.0 + s * 6.0
        p_rot["head"] = 8.0 + s * 4.0
    elif act == "wave":
        rdy = math.sin(t * 2.4 + phase) * 2.5
        p_rot["arm_right"] = -125.0 + math.sin(t * 8.5 + phase) * 24.0
        p_rot["head"] = math.sin(t * 3.0 + phase) * 5.0
    elif act == "sit":
        rdy = 18.0
        p_rot["leg_left"] = -78.0
        p_rot["leg_right"] = -74.0
        p_rot["arm_left"] = -18.0
        p_rot["arm_right"] = -14.0
        p_rot["head"] = math.sin(t * 1.8 + phase) * 3.0
    elif act == "jump":
        arc = math.sin(clamp01(frac) * math.pi)
        rdy = -arc * 68.0
        p_rot["arm_left"] = -40.0 - arc * 80.0
        p_rot["arm_right"] = -40.0 - arc * 80.0
        p_rot["leg_left"] = -arc * 22.0
        p_rot["leg_right"] = arc * 18.0
    elif act == "fall":
        # Smooth realistic collapse / falling onto side
        f = smoothstep(clamp01(frac))
        rrot = lerp(0.0, 86.0, f)
        rdy = lerp(0.0, 42.0, f)
        p_rot["arm_left"] = lerp(0.0, -110.0, f)
        p_rot["arm_right"] = lerp(0.0, -65.0, f)
        p_rot["leg_left"] = lerp(0.0, -18.0, f)
        p_rot["leg_right"] = lerp(0.0, 22.0, f)
        p_rot["head"] = lerp(0.0, -16.0, f)
    elif act == "row":
        s = math.sin(t * 3.6 + phase)
        rrot = s * 11.0
        p_rot["arm_left"] = -35.0 + s * 32.0
        p_rot["arm_right"] = -30.0 + s * 32.0
        p_rot["head"] = -s * 4.0
    else:  # idle
        rdy = math.sin(t * 2.1 + phase) * 2.6
        p_rot["head"] = math.sin(t * 1.6 + phase) * 3.0
        p_rot["arm_left"] = math.sin(t * 1.8 + phase) * 4.0
        p_rot["arm_right"] = -math.sin(t * 1.8 + phase) * 4.0

    # Gentle organic sway for extra / non-human limbs (tail, tentacles, wings, extra arms)
    standard = {"torso", "head", "arm_left", "arm_right", "leg_left", "leg_right"}
    for idx, pname in enumerate(part_names):
        if pname not in standard:
            if "wing" in pname.lower():
                p_rot[pname] = math.sin(t * 7.0 + phase + idx) * 28.0
            else:
                p_rot[pname] = math.sin(t * 3.4 + phase + idx * 1.3) * 14.0

    return rdx, rdy, rrot, p_rot, p_off


def _sample_keyframes(keyframes, frac):
    """Interpolate root `(dx, dy, rot)` and per-part `{name: {rot, dx, dy}}` from keyframes."""
    if not keyframes or not isinstance(keyframes, list):
        return {}, {}
    kfs = sorted([k for k in keyframes if isinstance(k, dict)], key=lambda k: float(k.get("t", 0.0)))
    if not kfs:
        return {}, {}

    if frac <= float(kfs[0].get("t", 0.0)):
        k0 = k1 = kfs[0]
        u = 0.0
    elif frac >= float(kfs[-1].get("t", 1.0)):
        k0 = k1 = kfs[-1]
        u = 0.0
    else:
        k0, k1, u = kfs[0], kfs[-1], 0.0
        for i in range(len(kfs) - 1):
            t0 = float(kfs[i].get("t", 0.0))
            t1 = float(kfs[i + 1].get("t", 1.0))
            if t0 <= frac <= t1:
                k0, k1 = kfs[i], kfs[i + 1]
                u = smoothstep((frac - t0) / max(1e-5, t1 - t0))
                break

    root_ov = {}
    for rk in ("dx", "dy", "rot"):
        if rk in k0 or rk in k1:
            v0 = float(k0.get(rk, k1.get(rk, 0.0)))
            v1 = float(k1.get(rk, k0.get(rk, 0.0)))
            root_ov[rk] = lerp(v0, v1, u)

    parts_ov = {}
    p0 = k0.get("parts", {}) if isinstance(k0.get("parts"), dict) else {}
    p1 = k1.get("parts", {}) if isinstance(k1.get("parts"), dict) else {}
    for pname in set(p0.keys()) | set(p1.keys()):
        d0 = p0.get(pname, {}) if isinstance(p0.get(pname), dict) else {}
        d1 = p1.get(pname, {}) if isinstance(p1.get(pname), dict) else {}
        entry = {}
        for field in ("rot", "dx", "dy"):
            if field in d0 or field in d1:
                v0 = float(d0.get(field, d1.get(field, 0.0)))
                v1 = float(d1.get(field, d0.get(field, 0.0)))
                entry[field] = lerp(v0, v1, u)
        if entry:
            parts_ov[pname] = entry

    return root_ov, parts_ov


def resolve_character_pose(char_def, scene_char, frac, t, phase=0.0):
    """
    Compute full world-space hierarchical bone transforms for a character.
    Returns `(root_dx, root_dy, root_rot_deg, sorted_bones_list)`.
    """
    raw_parts = (char_def or {}).get("parts", {})
    specs = {name: normalize_part_spec(name, val) for name, val in raw_parts.items()}
    if not specs:
        return 0.0, 0.0, 0.0, []

    action = scene_char.get("action", "idle")
    rdx, rdy, rrot, p_rot, p_off = _preset_action_pose(action, t, frac, phase, list(specs.keys()))

    # Layer explicit keyframes on top (overrides individual bones cleanly!)
    root_ov, parts_ov = _sample_keyframes(scene_char.get("keyframes"), frac)
    rdx = root_ov.get("dx", rdx)
    rdy = root_ov.get("dy", rdy)
    rrot = root_ov.get("rot", rrot)
    for pname, ov in parts_ov.items():
        if "rot" in ov:
            p_rot[pname] = ov["rot"]
        if "dx" in ov or "dy" in ov:
            p_off[pname] = (ov.get("dx", 0.0), ov.get("dy", 0.0))

    # Resolve parent -> child transforms safely (cycle-proof via memo + visiting set)
    resolved = {}
    visiting = set()

    def solve(name):
        if name in resolved:
            return resolved[name]
        if name in visiting or name not in specs:
            return (0.0, 0.0, rrot)
        visiting.add(name)
        sp = specs[name]
        parent = sp["parent"]
        if parent and parent in specs:
            px, py, pang = solve(parent)
        else:
            px, py, pang = (rdx, rdy, rrot)

        off_x, off_y = p_off.get(name, (0.0, 0.0))
        lx = sp["pivot"][0] + off_x
        ly = sp["pivot"][1] + off_y
        rx, ry = rotate_vec(lx, ly, pang)
        wx = px + rx
        wy = py + ry
        wang = pang + sp["base_rot"] + p_rot.get(name, 0.0)
        resolved[name] = (wx, wy, wang)
        visiting.discard(name)
        return resolved[name]

    bones = []
    for name, sp in specs.items():
        wx, wy, wang = solve(name)
        bones.append({
            "name": name,
            "shapes": sp["shapes"],
            "offset_x": wx,
            "offset_y": wy,
            "angle_deg": wang,
            "z": sp["z"],
            "has_joint": sp["parent"] is not None,
        })

    bones.sort(key=lambda b: b["z"])
    return rdx, rdy, rrot, bones


def transform_local_point(lx, ly, origin_x, origin_y, scale, angle_deg, flip_x=False):
    """Transform a local shape point around its bone's pivot with scale, rotation, and optional flip."""
    sx = -lx if flip_x else lx
    ang = -angle_deg if flip_x else angle_deg
    rx, ry = rotate_vec(sx * scale, ly * scale, ang)
    return origin_x + rx, origin_y + ry
