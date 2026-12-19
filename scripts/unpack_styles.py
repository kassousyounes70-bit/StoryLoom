#!/usr/bin/env python3
"""Verify, unpack, and optionally organize StoryLoom style packs into Android assets."""
import hashlib
import json
import os
import shutil
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MANIFEST_PATH = os.path.join(ROOT, "styles_manifest.json")
ASSETS_DIR = os.path.join(ROOT, "app", "src", "main", "assets")
STYLES_OUT = os.path.join(ASSETS_DIR, "styles")


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def main():
    with open(MANIFEST_PATH, "r", encoding="utf-8") as f:
        manifest = json.load(f)

    if os.path.exists(STYLES_OUT):
        shutil.rmtree(STYLES_OUT)
    os.makedirs(STYLES_OUT, exist_ok=True)

    # Copy manifest itself into assets so the app reads installed styles offline
    shutil.copy2(MANIFEST_PATH, os.path.join(ASSETS_DIR, "styles_manifest.json"))

    unpacked = []
    for st in manifest.get("styles", []):
        if not st.get("enabled", True):
            continue
        sid = st["id"]
        rel_zip = st["file"]
        zip_path = os.path.join(ROOT, rel_zip)
        if not os.path.exists(zip_path):
            print(f"ERROR: Missing style pack {zip_path}", file=sys.stderr)
            sys.exit(1)

        actual_sha = sha256_file(zip_path)
        expected_sha = st.get("sha256", "")
        if expected_sha and actual_sha != expected_sha:
            print(f"ERROR: SHA256 mismatch for {sid}: expected {expected_sha}, got {actual_sha}", file=sys.stderr)
            sys.exit(1)

        dest = os.path.join(STYLES_OUT, sid)
        os.makedirs(dest, exist_ok=True)
        with zipfile.ZipFile(zip_path, "r") as zf:
            # Strip top-level folder if present so SKILL.md lands directly inside assets/styles/<id>/
            names = [n for n in zf.namelist() if not n.endswith("/")]
            top_prefixes = {n.split("/")[0] for n in names if "/" in n}
            strip_prefix = (next(iter(top_prefixes)) + "/") if len(top_prefixes) == 1 else ""
            for info in zf.infolist():
                if info.is_dir():
                    continue
                target_rel = info.filename
                if strip_prefix and target_rel.startswith(strip_prefix):
                    target_rel = target_rel[len(strip_prefix):]
                target_rel = os.path.normpath(target_rel)
                if target_rel.startswith("..") or os.path.isabs(target_rel):
                    continue
                out_file = os.path.join(dest, target_rel)
                os.makedirs(os.path.dirname(out_file), exist_ok=True)
                with zf.open(info) as src, open(out_file, "wb") as dst:
                    shutil.copyfileobj(src, dst)

        # Verify optional AES encryption hook (if STYLE_PACK_KEY secret is set in CI)
        if os.environ.get("STYLE_PACK_KEY"):
            print(f"Note: STYLE_PACK_KEY detected for {sid} (integrate native AES-256-GCM decryptor before enabling).")

        unpacked.append(f"{sid}@{st.get('version', '1.0.0')}")
        print(f"Unpacked {sid} -> {dest}")

    print("SUCCESS:", ", ".join(unpacked))


if __name__ == "__main__":
    main()
