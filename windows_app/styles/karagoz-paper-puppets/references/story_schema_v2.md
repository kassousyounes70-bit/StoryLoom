# `story_v2.json` Schema (Karagoz Paper Puppets v2.0)

One single JSON file organized into **6 modular sections**:

1. `meta`
2. `backgrounds`
3. `characters`
4. `props`
5. `effects`
6. `scenes`

## Shape Primitives (used in `backgrounds`, `characters`, `props`)

All coordinates are normalized relative to the owning layer/part:
- **Background layers**: `x, y, w, h` in `0..1` fraction of canvas (`w, h` scaled to canvas size).
- **Character parts & props**: `x, y, w, h` in pixels relative to the part's origin `(0, 0)` on a nominal `100`-unit character scale.

Supported `type` values:
- `rect`: `{ "type": "rect", "x": 0, "y": 0, "w": 40, "h": 60, "color": "#4A584E", "radius": 8, "border": true }`
- `oval`: `{ "type": "oval", "x": 0, "y": 0, "w": 44, "h": 36, "color": "#D4B499", "border": true }`
- `circle`: `{ "type": "circle", "x": 0, "y": 0, "r": 18, "color": "#D4B499", "border": true }`
- `polygon`: `{ "type": "polygon", "points": [[0,-20],[18,12],[-18,12]], "color": "#333333", "border": true }`
- `line`: `{ "type": "line", "x1": -10, "y1": 0, "x2": 10, "y2": 0, "color": "#111111", "width": 3 }`

Setting `"border": true` (default for main pieces) automatically adds the signature **scissor-cut cream paper border** and soft shadow.

## Motion Modes (`actors[].action`)

- `idle`: Gentle breathing sway
- `walk`: Realistic alternating leg & arm step cycle
- `run`: Fast leaning stride with high knee & arm swing
- `zombie_limp`: Asymmetric dragging limp with outstretched arms
- `drive_bounce`: Seated road bounce (use inside a car prop)
- `boat_rock`: Gentle rolling sway (use inside a boat prop)
- `aim`: Raises right arm forward to aim flashlight/weapon
- `attack`: Sweeping lunge strike
- `fall`: Tilts downward smoothly
- `wave`: Friendly arm wave
- `jump`: Rhythmic vertical hop
- `dance`: Energetic bounce & swing

## Optional Per-Joint Keyframes (`actors[].keyframes`)

```json
"keyframes": [
  { "at": 0.0, "arm_r": 10, "leg_l": -15, "leg_r": 15 },
  { "at": 0.5, "arm_r": -75, "leg_l": 20, "leg_r": -20 },
  { "at": 1.0, "arm_r": -70, "leg_l": -15, "leg_r": 15 }
]
```
`at` is `0.0..1.0` normalized progress inside the scene; angles are in degrees.

## Transitions (`transition_in` / `transition_out`)

- `"cut"` (instant)
- `"fade_black"` (smooth fade through black, great for time jumps or boat arrival)
- `"wipe"` (horizontal paper wipe)
- `"iris"` (shrinking/expanding circular spotlight iris)

## Effects (`scenes[].effects[]`)

- `"fog"`, `"rain"`, `"embers"`, `"snow"`, `"dust"`, `"lightning"`, `"shake"`, `"confetti"`, `"waves"`, `"flashlight_beam"`
