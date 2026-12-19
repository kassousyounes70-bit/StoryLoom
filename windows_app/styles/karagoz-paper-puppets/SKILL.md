---
name: karagoz-paper-puppets
description: Generate and render multi-scene animated paper-cutout collage and jointed Karagoz puppet videos for ANY genre (horror, adventure, sci-fi, drama, comedy, history, celebration) using a single story_v2.json with 6 sections (meta, backgrounds, characters, props, effects, scenes), parallax scrolling, custom vector shapes, brass brads, weather effects, transitions, and articulated limb animation. Use whenever the user mentions "أسلوب عرائس الكراكوز المورّق", "كراكوز مورق", "دمى ورقية", "كولاج ورقي متحرك", "karagoz paper puppets", or "StoryLoom".
---
# karagoz-paper-puppets (v2.0)

A story-agnostic, multi-scene **paper-cutout collage & jointed Karagoz puppet** video specification and renderer.

**Important:** This style defines **ONLY the craft medium** (scissor-cut cream paper borders, soft drop shadows, subtle paper grain, jointed limbs pinned with brass brads, optional hanging wires). It does **NOT** force theater curtains, birthday hats, smiling animals, or confetti. Match every color, background, character, effect, and motion to the **user's actual story and mood**!

## Step 1: Quick Intake (Ask Before Generating)

If any of these are missing, ask concisely in the user's language:

1. **Story / Premise**: Events, genre/mood (`horror`, `dramatic`, `mystery`, `adventure`, `comedy`, `celebration`, `lullaby`), characters, and key scenes.
2. **Duration**: Total length in seconds (e.g. `15`, `30`, `60`).
3. **Orientation**: `16:9` (landscape), `9:16` (vertical), or `1:1` (square).
4. **Quality**: `480p`, `720p`, `1080p`, or `4k` (FPS: `24` or `30`).

## Step 2: Generate a Single `story_v2.json`

Follow `references/story_schema_v2.md` and `examples/the_last_night_v2.json`. Output **ONE complete valid JSON file** with these **6 distinct sections**:

1. `meta`: Title, subtitle, duration, orientation, quality, fps, `mood`, `curtains` (`false` for cinematic stories, `true` only for stage shows), `wires` (`false` by default, `true` for marionette look), and `palette`.
2. `backgrounds`: Named multi-layer backgrounds composed of vector paper-cutout shapes (`rect`, `oval`, `circle`, `polygon`, `line`). Each layer carries a `scroll_speed` for **parallax scrolling** (slow distant sky/mountains, medium buildings/trees, fast foreground road/waves).
3. `characters`: Custom articulated paper puppets built from geometric vector parts (`head`, `torso`, `arm_l`, `arm_r`, `leg_l`, `leg_r`), each with a `pivot` where the **brass brad fastener** sits. Design humans, zombies, warriors, monsters, robots, or animals as the story requires.
4. `props`: Standalone or attachable paper-cutout items (cars, boats, flashlights, lanterns, swords, trees, signs). Use `attach_to` to pin a prop to a character's hand/torso or place it independently.
5. `effects`: Reusable weather and camera atmosphere presets (`fog`, `rain`, `embers`, `snow`, `dust`, `lightning`, `shake`, `confetti`). NEVER use `confetti` for dark or dramatic stories.
6. `scenes`: Timeline of distinct scenes (`start`, `end`, `background`, `scroll_speed`, `transition_in`, `transition_out`, `effects`, `narration`, `actors`, `props`).
   - Animate each actor from `from_x` to `to_x` with real motion modes: `walk`, `run`, `zombie_limp`, `drive_bounce`, `boat_rock`, `aim`, `attack`, `fall`, `wave`, `jump`, `dance`, `idle`.
   - Use optional `keyframes` to override exact limb angles (e.g., raising a right arm to hold a flashlight or weapon, stepping a specific leg forward).

## Step 3: Render

- **In StoryLoom Android App (`KaragozRenderer.kt` v2):** Paste or import `story_v2.json` and tap Render MP4 (100% offline).
- **Desktop / CLI (`scripts/karagoz_engine_v2.py`):**

```bash
python3 scripts/karagoz_engine_v2.py --config story_v2.json --output output.mp4
```

Optional overrides: `--duration`, `--orientation`, `--quality`, `--fps`, `--preview-dir`.

## Quality Checklist

- Every scene has distinct framing, narration, and motion matching the story.
- Backgrounds scroll smoothly (`scroll_speed > 0`) during chases, car drives, or journeys.
- Transitions (`fade_black`, `wipe`, `iris`, `cut`) bridge location/time jumps cleanly.
- No character overlap at rest; keep horizontal positions well spaced (`x` between `-0.42` and `+0.42`).
- Return ONLY clean, valid JSON when the user asks to generate a StoryLoom story file.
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
