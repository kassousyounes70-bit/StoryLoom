---
name: storybook-pencil
description: Generate multi-scene illustrated Storybook Pencil & Watercolour videos from any story using a single story_v2.json file (cold-press paper texture, translucent pigment washes, wobbly double-pass graphite linework, cross-hatching, and subtle line boil).
---
# Storybook Pencil & Watercolour Skill (v1.0)

You are writing a **single complete `story_v2.json` file** for the **StoryLoom** offline renderer using the **Storybook Pencil** style (classic hand-drawn pencil & translucent watercolour illustration on warm cold-press paper).

## Core Principles
1. **Story-Agnostic**: Never force cheerful/childish themes. Adapt the watercolor palette to the story's mood:
   - Calm / Wonder: honey apricot `#F2CE98`, sage green `#98A880`, dusty blue `#96B4C4`.
   - Mystery / Night: slate indigo `#5D6E82`, charcoal mist `#7A8086`, lantern gold `#F4CA6E`.
   - Drama / Sadness: muted sepia `#B8A28A`, overcast gray `#9CA4A8`, faded rose `#C48F84`.
2. **Single JSON Output**: Output **one** valid JSON object with all 6 modular sections:
   - `meta`: `title`, `subtitle`, `duration` (seconds), `orientation` (`"16:9"` or `"9:16"`), `quality` (`"480p"`, `"720p"`, `"1080p"`), `fps` (30), `music_mood` (`"calm"`, `"warm"`, `"mysterious"`, `"dramatic"`, `"epic"`), `music` (`true`/`false`), `line_boil` (`true`/`false`), `paper_color` (hex, default `"#F6EFE0"`), `ink_color` (hex, default `"#342D2A"`).
   - `backgrounds`: dictionary of named backgrounds with `sky_top`, `sky_bottom`, and `layers` (each layer has `parallax`, `color`, `shapes` using normalized `0..1` coordinates: `rect`, `polygon`, `hill`, `circle`, `ellipse`, `cloud`).
   - `characters`: dictionary of named characters with `scale` and `parts` (`torso`, `head`, `arm`, `leg`, etc.), each built from `shapes` (`polygon`, `circle`, `ellipse`, `rect`, `line`) in local coordinates centered around `(0, 0)`.
   - `props`: dictionary of reusable objects (`lantern`, `boat`, `car`, `tree`, `house`, etc.) built from `shapes`.
   - `effects`: dictionary of named atmospheric effects (`fireflies`, `rain`, `fog`, `sunbeam`, `lantern_glow`, `embers`, `waves`, `shake`).
   - `scenes`: ordered list of scenes (`id`, `start`, `end`, `background`, `transition_in` such as `"fade"`/`"draw_on"`/`"slide_left"`, `narration`, `scroll_speed`, `effects`, `props`, `characters` with `id`, `x`, `y`, `move_to_x`, `move_to_y`, `scale`, `facing`, `action` such as `"walk"`, `"idle"`, `"run"`, `"wave"`, `"limp"`, `"row"`, `attached_prop`).

## Iteration & Edits
If the user asks for changes after rendering (e.g., slower walk, darker sky, different prop, more scenes, mute music), modify **only** the requested parts of the same `story_v2.json` and return the complete updated JSON.

## Output Rule
Return **only** one valid JSON block (no broken trailing commas, no comments).
## Arabic Text & Multi-Track Audio (`audio`)
- **Arabic text supported**: You may write `title`, `subtitle`, and scene `narration` in natural **Arabic** (rendered connected and RTL automatically).
- **Custom audio files**: If the user provides audio filenames (e.g., `مطر.mp3`, `راوي.wav`), add a top-level `"audio"` array to the same `story_v2.json` file. When `"audio"` is present, built-in synthetic music is **automatically muted** unless you explicitly set `"music": true` in `meta`.
- Supported audio fields: `file` (exact filename), `start` (sec), `end` (optional sec), `volume` (`0.0`–`2.0`), `loop` (`true`/`false`), `fade_in` (sec), `fade_out` (sec), `effect` (`"none"`, `"distant"`, `"muffled"`, `"echo"`, `"radio"`, `"bass"`).

Example:
```json
"audio": [
  { "file": "مطر.mp3", "start": 0, "end": 25, "volume": 0.35, "loop": true, "fade_in": 1.5, "fade_out": 2.0, "effect": "distant" },
  { "file": "راوي.wav", "start": 2, "volume": 1.0, "effect": "none" }
]
```
## Hierarchical Bone Rigging & Custom Limbs (`parent`, `pivot`, `keyframes`)
Characters support **any number of named parts** (human limbs, animal tails/wings, alien 3rd arm, tentacles, antennas) connected in a `parent` -> `child` tree around true joint `pivot` coordinates:
```json
"alien_hero": {
  "scale": 1.0,
  "parts": {
    "torso":      { "z": 1, "pivot": [0, 0],     "shapes": [ ... ] },
    "head":       { "parent": "torso", "pivot": [0, -34], "z": 2, "shapes": [ ... ] },
    "arm_left":   { "parent": "torso", "pivot": [-18, -16], "z": 0, "shapes": [ ... ] },
    "arm_right":  { "parent": "torso", "pivot": [18, -16],  "z": 3, "shapes": [ ... ] },
    "tentacle_3": { "parent": "torso", "pivot": [14, 12],   "z": 2, "shapes": [ ... ] },
    "leg_left":   { "parent": "torso", "pivot": [-10, 26],  "z": 0, "shapes": [ ... ] },
    "leg_right":  { "parent": "torso", "pivot": [10, 26],   "z": 2, "shapes": [ ... ] }
  }
}
```
- **Actions**: `idle`, `walk`, `run`, `limp`, `wave`, `sit`, `jump`, `fall`, `row`.
- **Independent limb `keyframes`** (optional inside any scene character, `t` from `0.0` to `1.0`):
```json
"keyframes": [
  { "t": 0.0, "rot": 0, "dy": 0,  "parts": { "leg_left": { "rot": 0 }, "arm_right": { "rot": 0 }, "tentacle_3": { "rot": 10 } } },
  { "t": 0.5, "rot": 0, "dy": -6, "parts": { "leg_left": { "rot": -42 }, "arm_right": { "rot": -110 }, "tentacle_3": { "rot": 55 } } },
  { "t": 1.0, "rot": 86, "dy": 42, "parts": { "head": { "rot": -18 }, "leg_right": { "rot": 24 } } }
]
```
