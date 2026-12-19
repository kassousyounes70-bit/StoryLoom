"""Procedural music-box and marionette-theater audio synthesizer (NumPy + wave)."""
import math
import wave
import numpy as np


MOODS = {
    "celebration": {
        "scale": [523.25, 587.33, 659.25, 698.46, 783.99, 880.00, 987.77, 1046.50, 1318.51, 1567.98],
        "bass": [130.81, 164.81, 174.61, 196.00],
        "bpm": 120,
        "pad": [130.81, 196.00, 261.63],
        "woodblock": True,
    },
    "whimsical": {
        "scale": [587.33, 659.25, 739.99, 783.99, 880.00, 987.77, 1174.66, 1318.51],
        "bass": [146.83, 185.00, 196.00, 220.00],
        "bpm": 116,
        "pad": [146.83, 220.00, 293.66],
        "woodblock": True,
    },
    "mysterious": {
        "scale": [440.00, 493.88, 523.25, 587.33, 659.25, 783.99, 880.00],
        "bass": [110.00, 130.81, 123.47, 110.00],
        "bpm": 92,
        "pad": [110.00, 164.81, 220.00],
        "woodblock": False,
    },
    "lullaby": {
        "scale": [523.25, 659.25, 783.99, 880.00, 1046.50, 987.77, 783.99, 659.25],
        "bass": [130.81, 174.61, 196.00, 130.81],
        "bpm": 82,
        "pad": [130.81, 164.81, 196.00, 261.63],
        "woodblock": False,
    },
}


def generate_soundtrack(path: str, duration: float, mood: str = "celebration", sr: int = 44100) -> str:
    cfg = MOODS.get(mood, MOODS["celebration"])
    scale = cfg["scale"]
    bass_prog = cfg["bass"]
    beat = 60.0 / cfg["bpm"]

    n = int(sr * duration)
    t = np.linspace(0, duration, n, endpoint=False)
    left = np.zeros(n, dtype=np.float64)
    right = np.zeros(n, dtype=np.float64)

    def add_pluck(start_s, freq, amp=0.14, decay=0.45, pan=0.0):
        i0 = int(start_s * sr)
        i1 = min(n, i0 + int(decay * 3.0 * sr))
        if i0 >= n or i1 <= i0:
            return
        lt = np.arange(i1 - i0) / sr
        env = np.exp(-lt / (decay * 0.45)) * (1.0 - np.exp(-lt / 0.006))
        sig = (
            np.sin(2 * np.pi * freq * lt)
            + 0.38 * np.sin(2 * np.pi * freq * 2.0 * lt) * np.exp(-lt / 0.18)
            + 0.14 * np.sin(2 * np.pi * freq * 3.0 * lt) * np.exp(-lt / 0.09)
        ) * env * amp
        gl = math.sqrt(0.5 * (1.0 - pan))
        gr = math.sqrt(0.5 * (1.0 + pan))
        left[i0:i1] += sig * gl
        right[i0:i1] += sig * gr

    def add_woodblock(start_s, freq=620.0, amp=0.045, pan=0.0):
        i0 = int(start_s * sr)
        i1 = min(n, i0 + int(0.09 * sr))
        if i0 >= n or i1 <= i0:
            return
        lt = np.arange(i1 - i0) / sr
        sig = np.sin(2 * np.pi * freq * lt) * np.exp(-lt / 0.022) * amp
        gl = math.sqrt(0.5 * (1.0 - pan))
        gr = math.sqrt(0.5 * (1.0 + pan))
        left[i0:i1] += sig * gl
        right[i0:i1] += sig * gr

    # Deterministic playful melody pattern across entire duration
    pattern = [0, 2, 4, 7, 5, 4, 3, 2, 1, 2, 4, 2, 0, 1, 3, 5]
    mt = 0.4
    idx = 0
    while mt < duration - 1.0:
        note_idx = pattern[idx % len(pattern)] % len(scale)
        freq = scale[note_idx]
        is_finale = mt >= duration * 0.78
        amp = 0.12 if not is_finale else 0.135
        dec = 0.45 if not is_finale else 0.7
        pan = math.sin(idx * 0.7) * 0.45
        add_pluck(mt, freq, amp=amp, decay=dec, pan=pan)
        step = beat * (0.5 if (is_finale and idx % 3 == 0) else 1.0)
        mt += step
        idx += 1

    # Bass + optional woodblock groove
    bt = min(3.5, duration * 0.12)
    bi = 0
    while bt < duration - 1.8:
        bf = bass_prog[(bi // 4) % len(bass_prog)]
        if bi % 2 == 0:
            add_pluck(bt, bf, amp=0.12, decay=0.36, pan=-0.15)
            if cfg["woodblock"]:
                add_woodblock(bt, 520.0, amp=0.042, pan=-0.25)
        else:
            add_pluck(bt, bf * 1.5, amp=0.085, decay=0.28, pan=0.15)
            if cfg["woodblock"]:
                add_woodblock(bt, 780.0, amp=0.036, pan=0.25)
        bt += beat
        bi += 1

    # Warm ambient pad
    env = np.clip(t / 1.4, 0, 1) * np.clip((duration - t) / 2.2, 0, 1)
    pad = np.zeros(n, dtype=np.float64)
    for f in cfg["pad"]:
        pad += (0.042 / len(cfg["pad"]) * 2.2) * np.sin(2 * np.pi * f * t)
    pad *= env
    left += pad
    right += pad

    # Master fade in/out
    master = np.clip(t / 0.5, 0, 1) * np.clip((duration - t) / 2.0, 0, 1)
    left = np.clip(left * master, -0.95, 0.95)
    right = np.clip(right * master, -0.95, 0.95)

    with wave.open(path, "w") as wf:
        wf.setnchannels(2)
        wf.setsampwidth(2)
        wf.setframerate(sr)
        inter = np.empty(n * 2, dtype=np.int16)
        inter[0::2] = (left * 32767).astype(np.int16)
        inter[1::2] = (right * 32767).astype(np.int16)
        wf.writeframes(inter.tobytes())
    return path
