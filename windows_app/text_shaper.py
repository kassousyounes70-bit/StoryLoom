#!/usr/bin/env python3
"""
Arabic & bidirectional text shaping helper for StoryLoom Desktop.
Uses arabic-reshaper + python-bidi when available so Arabic titles,
subtitles, and narration render connected and RTL inside Pillow.
"""
import os
import re
from PIL import ImageFont

try:
    import arabic_reshaper  # type: ignore
    from bidi.algorithm import get_display  # type: ignore
    HAS_BIDI = True
except Exception:
    HAS_BIDI = False

ARABIC_RE = re.compile(r"[\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF\uFB50-\uFDFF\uFE70-\uFEFF]")


def contains_arabic(text):
    return bool(text and ARABIC_RE.search(str(text)))


def shape_text(text):
    """Return visually ordered, connected text ready for Pillow's draw.text()."""
    if not text:
        return ""
    s = str(text)
    if contains_arabic(s) and HAS_BIDI:
        try:
            reshaped = arabic_reshaper.reshape(s)
            return get_display(reshaped)
        except Exception:
            return s
    return s


def get_text_font(size, bold=True, italic=False, arabic=False):
    """Pick the best available font; prefers bundled fonts/, then Windows Arabic-capable fonts."""
    base_dir = os.path.dirname(os.path.abspath(__file__))
    candidates = []

    # Optional bundled custom fonts placed under fonts/
    bundled = [
        "Cairo-Bold.ttf" if bold else "Cairo-Regular.ttf",
        "Amiri-Bold.ttf" if bold else "Amiri-Regular.ttf",
        "Tajawal-Bold.ttf" if bold else "Tajawal-Regular.ttf",
    ]
    for fn in bundled:
        candidates.append(os.path.join(base_dir, "fonts", fn))

    if arabic:
        # Windows system fonts with crisp Arabic glyph coverage
        candidates.extend([
            r"C:\Windows\Fonts\tahomabd.ttf" if bold else r"C:\Windows\Fonts\tahoma.ttf",
            r"C:\Windows\Fonts\segoeuib.ttf" if bold else r"C:\Windows\Fonts\segoeui.ttf",
            r"C:\Windows\Fonts\arialbd.ttf" if bold else r"C:\Windows\Fonts\arial.ttf",
            "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf" if bold else "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
        ])
    else:
        if italic:
            candidates.extend([
                r"C:\Windows\Fonts\georgiai.ttf",
                "/usr/share/fonts/truetype/remy-style-packs/EBGaramond-Italic.ttf",
            ])
        candidates.extend([
            r"C:\Windows\Fonts\segoeuib.ttf" if bold else r"C:\Windows\Fonts\segoeui.ttf",
            r"C:\Windows\Fonts\arialbd.ttf" if bold else r"C:\Windows\Fonts\arial.ttf",
            "/usr/share/fonts/truetype/remy-style-packs/CormorantGaramond-Bold.ttf",
            "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf" if bold else "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
        ])

    for p in candidates:
        if p and os.path.exists(p):
            try:
                return ImageFont.truetype(p, max(10, int(size)))
            except Exception:
                pass
    return ImageFont.load_default()
