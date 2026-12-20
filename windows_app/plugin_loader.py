#!/usr/bin/env python3
"""Dynamic Style Plugin Loader for StoryLoom Windows Desktop.

Scans APP_DIR/styles/<id>/ for downloadable style packs containing:
  - manifest.json  (id, name, version, windows_entry, windows_renderer, sample, ...)
  - engine.py      (Python renderer module loaded dynamically via importlib)

Allows adding brand-new animation styles via Vercel WITHOUT rebuilding StoryLoom.exe!
"""

import importlib.util
import json
import os
import sys


def load_plugin_from_dir(style_dir):
    manifest_path = os.path.join(style_dir, "manifest.json")
    if not os.path.isfile(manifest_path):
        return None
    try:
        with open(manifest_path, "r", encoding="utf-8") as f:
            mf = json.load(f)
    except Exception:
        return None

    style_id = mf.get("id") or os.path.basename(style_dir)
    entry_file = mf.get("windows_entry", "engine.py")
    fn_name = mf.get("windows_renderer", "render")
    entry_path = os.path.join(style_dir, entry_file)
    if not os.path.isfile(entry_path):
        return None

    # Make plugin folder importable cleanly without polluting sys.modules
    mod_name = f"storyloom_plugin_{style_id.replace('-', '_')}"
    spec = importlib.util.spec_from_file_location(mod_name, entry_path)
    if spec is None or spec.loader is None:
        return None
    mod = importlib.util.module_from_spec(spec)
    sys.modules[mod_name] = mod
    spec.loader.exec_module(mod)
    renderer = getattr(mod, fn_name, None)
    if not callable(renderer):
        return None

    return {
        "id": style_id,
        "name": mf.get("name", style_id),
        "badge": mf.get("badge", f"إضافة · v{mf.get('version', '1.0')}"),
        "desc": mf.get("description", ""),
        "folder": style_dir,
        "sample": mf.get("sample", "story_v2.json"),
        "accent": mf.get("accent", "#2563EB"),
        "renderer": renderer,
        "is_plugin": True,
        "version": mf.get("version", "1.0.0"),
    }


def discover_plugins(styles_root, skip_ids=None):
    skip = set(skip_ids or ())
    found = []
    if not styles_root or not os.path.isdir(styles_root):
        return found
    for name in sorted(os.listdir(styles_root)):
        full = os.path.join(styles_root, name)
        if not os.path.isdir(full):
            continue
        plugin = load_plugin_from_dir(full)
        if plugin and plugin["id"] not in skip:
            found.append(plugin)
    return found
