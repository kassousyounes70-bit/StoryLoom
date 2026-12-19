# Storybook Pencil `story_v2.json` Schema (v1.0)

Uses the exact same 6-section single-file contract as StoryLoom v2.0:

1. **`meta`**:
   - `title` (string), `subtitle` (string)
   - `duration` (number, 3–120 seconds)
   - `orientation` (`"16:9"` | `"9:16"`)
   - `quality` (`"480p"` | `"720p"` | `"1080p"`)
   - `fps` (`15`–`30`, recommended `30`)
   - `music_mood` (`"calm"` | `"warm"` | `"mysterious"` | `"dramatic"` | `"epic"`)
   - `music` (boolean, default `true`)
   - `paper_color` (hex, default `"#F6EFE0"`)
   - `ink_color` (hex, default `"#342D2A"`)
   - `line_boil` (boolean, default `true`)

2. **`backgrounds.<bg_id>`**:
   - `sky_top`, `sky_bottom` (hex)
   - `layers`: array of `{ "parallax": 0.0..1.0, "color": "#hex", "alpha": 0.4..0.95, "hatch": true/false, "shapes": [...] }`
   - Normalized shape coordinates (`x, y, w, h` or `points` in `0.0..1.0`).

3. **`characters.<char_id>`**:
   - `scale` (number, default `1.0`)
   - `parts`: object containing shape arrays (e.g., `torso`, `head`, `arm_front`, `arm_back`, `leg_front`, `leg_back`).

4. **`props.<prop_id>`**:
   - `shapes`: array of shape objects (`rect`, `polygon`, `circle`, `ellipse`, `line`).

5. **`effects.<fx_id>`**:
   - `type`: `"fireflies"` | `"rain"` | `"fog"` | `"sunbeam"` | `"lantern_glow"` | `"embers"` | `"waves"` | `"shake"`
   - `color` (hex), `intensity` (`0.1`–`1.0`)

6. **`scenes[]`**:
   - `id`, `start`, `end`, `background`, `transition_in` (`"fade"` | `"draw_on"` | `"slide_left"` | `"cut"`)
   - `narration` (optional caption text shown softly at bottom)
   - `scroll_speed` (horizontal parallax scroll speed, pixels/sec)
   - `effects` (list of effect IDs)
   - `props` (list of `{ "id", "x", "y", "scale", "bob": true/false }`)
   - `characters` (list of `{ "id", "x", "y", "move_to_x", "move_to_y", "scale", "facing", "action", "attached_prop" }`)
