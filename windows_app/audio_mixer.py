#!/usr/bin/env python3
"""
Multi-track FFmpeg audio mixer for StoryLoom Desktop.
Reads the optional `audio` array from story_v2.json, locates each file inside
the user's `audio/` folder (supports Arabic filenames like مطر.mp3), applies
start/end trimming, loop, volume, fade_in/fade_out, and effects, then mixes
everything cleanly with optional built-in background music.
"""
import os
import subprocess

SUPPORTED_EXTS = (".mp3", ".wav", ".m4a", ".ogg", ".flac", ".aac")

EFFECT_FILTERS = {
    "none": "",
    "distant": "lowpass=f=1800,aecho=0.8:0.75:90:0.25",
    "muffled": "lowpass=f=950",
    "echo": "aecho=0.8:0.88:220:0.35",
    "radio": "highpass=f=450,lowpass=f=3200",
    "bass": "bass=g=6:f=110",
}


def list_audio_files(audio_dir):
    if not audio_dir or not os.path.isdir(audio_dir):
        return []
    out = []
    for name in sorted(os.listdir(audio_dir)):
        if name.lower().endswith(SUPPORTED_EXTS):
            out.append(name)
    return out


def resolve_audio_path(name, audio_dir):
    if not name:
        return None
    raw = str(name).strip()
    if os.path.isabs(raw) and os.path.exists(raw):
        return raw
    if audio_dir:
        cand = os.path.join(audio_dir, raw)
        if os.path.exists(cand):
            return cand
        # Case-insensitive fallback
        lower = raw.lower()
        if os.path.isdir(audio_dir):
            for entry in os.listdir(audio_dir):
                if entry.lower() == lower:
                    return os.path.join(audio_dir, entry)
    return None


def build_mixed_audio(ffmpeg_bin, out_wav, duration, cfg_audio, audio_dir=None, base_music_wav=None):
    """
    Mixes `base_music_wav` (optional) + all valid tracks in `cfg_audio` into `out_wav`
    of exact length `duration` seconds.
    Returns (success_bool, warnings_list).
    """
    warnings = []
    inputs = []
    if base_music_wav and os.path.exists(base_music_wav):
        inputs.append({
            "path": base_music_wav,
            "start": 0.0,
            "end": duration,
            "volume": 1.0,
            "loop": False,
            "fade_in": 0.0,
            "fade_out": 0.0,
            "effect": "none",
        })

    for item in (cfg_audio or []):
        if not isinstance(item, dict):
            continue
        fname = item.get("file", "")
        full = resolve_audio_path(fname, audio_dir)
        if not full:
            warnings.append(f"ملف الصوت غير موجود: {fname}")
            continue
        start = max(0.0, float(item.get("start", 0.0)))
        end_raw = item.get("end", None)
        end = float(end_raw) if end_raw is not None else duration
        end = max(start + 0.1, min(duration, end))
        inputs.append({
            "path": full,
            "start": start,
            "end": end,
            "volume": max(0.0, min(3.0, float(item.get("volume", 1.0)))),
            "loop": bool(item.get("loop", False)),
            "fade_in": max(0.0, float(item.get("fade_in", 0.0))),
            "fade_out": max(0.0, float(item.get("fade_out", 0.0))),
            "effect": str(item.get("effect", "none")).lower().strip(),
        })

    if not inputs:
        return False, warnings

    cmd = [ffmpeg_bin, "-y"]
    filter_parts = []
    mix_labels = []

    for idx, tr in enumerate(inputs):
        if tr["loop"]:
            cmd.extend(["-stream_loop", "-1"])
        cmd.extend(["-i", tr["path"]])

        clip_len = max(0.1, tr["end"] - tr["start"])
        chain = [
            f"aformat=sample_rates=44100:channel_layouts=stereo",
            f"atrim=0:{clip_len:.3f}",
            "asetpts=PTS-STARTPTS",
        ]
        eff = EFFECT_FILTERS.get(tr["effect"], "")
        if eff:
            chain.append(eff)
        if tr["fade_in"] > 0.01:
            chain.append(f"afade=t=in:st=0:d={min(tr['fade_in'], clip_len):.3f}")
        if tr["fade_out"] > 0.01:
            st_out = max(0.0, clip_len - tr["fade_out"])
            chain.append(f"afade=t=out:st={st_out:.3f}:d={min(tr['fade_out'], clip_len):.3f}")
        if abs(tr["volume"] - 1.0) > 0.001:
            chain.append(f"volume={tr['volume']:.3f}")
        delay_ms = int(round(tr["start"] * 1000.0))
        if delay_ms > 0:
            chain.append(f"adelay={delay_ms}|{delay_ms}")

        lbl = f"a{idx}"
        filter_parts.append(f"[{idx}:a]" + ",".join(chain) + f"[{lbl}]")
        mix_labels.append(f"[{lbl}]")

    if len(mix_labels) == 1:
        filter_parts.append(f"{mix_labels[0]}apad=whole_dur={duration:.3f},atrim=0:{duration:.3f}[aout]")
    else:
        n = len(mix_labels)
        joined = "".join(mix_labels)
        filter_parts.append(f"{joined}amix=inputs={n}:duration=longest:dropout_transition=0:normalize=0,apad=whole_dur={duration:.3f},atrim=0:{duration:.3f},alimiter=limit=0.95[aout]")

    cmd.extend([
        "-filter_complex", ";".join(filter_parts),
        "-map", "[aout]",
        "-c:a", "pcm_s16le",
        "-ar", "44100",
        "-ac", "2",
        "-t", f"{duration:.3f}",
        out_wav,
    ])

    creationflags = 0x08000000 if os.name == "nt" else 0
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, creationflags=creationflags)
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="ignore")[-800:]
        warnings.append(f"تعذّر دمج الصوت: {err}")
        return False, warnings
    return True, warnings
