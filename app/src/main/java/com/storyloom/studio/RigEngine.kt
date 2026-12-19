package com.storyloom.studio

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

/**
 * StoryLoom Universal Hierarchical Rigging Engine (Kotlin port of rig_engine.py).
 * Shared by ALL Android renderers (Karagoz Paper Puppets, Storybook Pencil, future styles).
 * Supports unlimited custom named bones, parent -> child hierarchy, joint pivots,
 * built-in actions (idle, walk, run, limp, wave, sit, jump, fall, row), and per-limb keyframes.
 */
object RigEngine {

    data class PartSpec(
        val name: String,
        val parent: String?,
        val pivotX: Float,
        val pivotY: Float,
        val z: Int,
        val baseRot: Float,
        val shapes: JSONArray
    )

    data class ResolvedBone(
        val name: String,
        val shapes: JSONArray,
        val offsetX: Float,
        val offsetY: Float,
        val angleDeg: Float,
        val z: Int,
        val hasJoint: Boolean
    )

    data class CharacterPose(
        val rootDx: Float,
        val rootDy: Float,
        val rootRotDeg: Float,
        val bones: List<ResolvedBone>
    )

    private fun clamp01(x: Float) = x.coerceIn(0f, 1f)
    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
    private fun smoothstep(t: Float): Float {
        val u = clamp01(t)
        return u * u * (3f - 2f * u)
    }

    private fun rotateVec(dx: Float, dy: Float, angleDeg: Float): Pair<Float, Float> {
        val r = Math.toRadians(angleDeg.toDouble())
        val ca = cos(r).toFloat()
        val sa = sin(r).toFloat()
        return (dx * ca - dy * sa) to (dx * sa + dy * ca)
    }

    fun hasCustomRig(charDef: JSONObject?): Boolean {
        val parts = charDef?.optJSONObject("parts") ?: return false
        val keys = parts.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (parts.optJSONObject(k) != null) return true
        }
        return false
    }

    private fun normalizePart(name: String, raw: Any?): PartSpec {
        return when (raw) {
            is JSONArray -> PartSpec(name, null, 0f, 0f, 0, 0f, raw)
            is JSONObject -> {
                val piv = raw.optJSONArray("pivot")
                val px = if (piv != null && piv.length() >= 2) piv.optDouble(0, 0.0).toFloat() else 0f
                val py = if (piv != null && piv.length() >= 2) piv.optDouble(1, 0.0).toFloat() else 0f
                val parentRaw = raw.optString("parent", "")
                PartSpec(
                    name = name,
                    parent = parentRaw.takeIf { it.isNotBlank() && it != "null" },
                    pivotX = px,
                    pivotY = py,
                    z = raw.optInt("z", 0),
                    baseRot = raw.optDouble("rot", 0.0).toFloat(),
                    shapes = raw.optJSONArray("shapes") ?: JSONArray()
                )
            }
            else -> PartSpec(name, null, 0f, 0f, 0, 0f, JSONArray())
        }
    }

    fun resolveCharacterPose(
        charDef: JSONObject?,
        sceneChar: JSONObject,
        frac: Float,
        t: Float,
        phase: Float = 0f
    ): CharacterPose {
        val rawParts = charDef?.optJSONObject("parts") ?: return CharacterPose(0f, 0f, 0f, emptyList())
        val specs = LinkedHashMap<String, PartSpec>()
        val pKeys = rawParts.keys()
        while (pKeys.hasNext()) {
            val k = pKeys.next()
            specs[k] = normalizePart(k, rawParts.opt(k))
        }
        if (specs.isEmpty()) return CharacterPose(0f, 0f, 0f, emptyList())

        val action = sceneChar.optString("action", "idle").lowercase().trim()
        var rdx = 0f
        var rdy = 0f
        var rrot = 0f
        val pRot = HashMap<String, Float>()
        val pOff = HashMap<String, Pair<Float, Float>>()

        when (action) {
            "walk" -> {
                val s = sin(t * 6.0f + phase)
                rdy = -abs(cos(t * 6.0f + phase)) * 5f
                pRot["leg_left"] = s * 24f
                pRot["leg_right"] = -s * 24f
                pRot["arm_left"] = -s * 22f
                pRot["arm_right"] = s * 22f
                pRot["head"] = sin(t * 3.0f + phase) * 3f
                rrot = s * 2.5f
            }
            "run" -> {
                val s = sin(t * 10.5f + phase)
                rdy = -abs(cos(t * 10.5f + phase)) * 12f
                rrot = 10f + s * 4f
                pRot["leg_left"] = s * 42f
                pRot["leg_right"] = -s * 42f
                pRot["arm_left"] = -s * 40f
                pRot["arm_right"] = s * 40f
                pRot["head"] = -6f
            }
            "limp" -> {
                val s = sin(t * 4.2f + phase)
                rdy = max(0f, s) * 8f
                rrot = 6f + max(0f, s) * 9f
                pRot["leg_left"] = s * 16f
                pRot["leg_right"] = max(-8f, -s * 24f)
                pRot["arm_left"] = -s * 14f
                pRot["arm_right"] = 18f + s * 6f
                pRot["head"] = 8f + s * 4f
            }
            "wave" -> {
                rdy = sin(t * 2.4f + phase) * 2.5f
                pRot["arm_right"] = -125f + sin(t * 8.5f + phase) * 24f
                pRot["head"] = sin(t * 3.0f + phase) * 5f
            }
            "sit" -> {
                rdy = 18f
                pRot["leg_left"] = -78f
                pRot["leg_right"] = -74f
                pRot["arm_left"] = -18f
                pRot["arm_right"] = -14f
                pRot["head"] = sin(t * 1.8f + phase) * 3f
            }
            "jump" -> {
                val arc = sin(clamp01(frac) * PI.toFloat())
                rdy = -arc * 68f
                pRot["arm_left"] = -40f - arc * 80f
                pRot["arm_right"] = -40f - arc * 80f
                pRot["leg_left"] = -arc * 22f
                pRot["leg_right"] = arc * 18f
            }
            "fall" -> {
                val f = smoothstep(clamp01(frac))
                rrot = lerp(0f, 86f, f)
                rdy = lerp(0f, 42f, f)
                pRot["arm_left"] = lerp(0f, -110f, f)
                pRot["arm_right"] = lerp(0f, -65f, f)
                pRot["leg_left"] = lerp(0f, -18f, f)
                pRot["leg_right"] = lerp(0f, 22f, f)
                pRot["head"] = lerp(0f, -16f, f)
            }
            "row" -> {
                val s = sin(t * 3.6f + phase)
                rrot = s * 11f
                pRot["arm_left"] = -35f + s * 32f
                pRot["arm_right"] = -30f + s * 32f
                pRot["head"] = -s * 4f
            }
            else -> {
                rdy = sin(t * 2.1f + phase) * 2.6f
                pRot["head"] = sin(t * 1.6f + phase) * 3f
                pRot["arm_left"] = sin(t * 1.8f + phase) * 4f
                pRot["arm_right"] = -sin(t * 1.8f + phase) * 4f
            }
        }

        // Gentle organic sway for extra / non-human bones (tentacles, tail, wings, 3rd arm)
        val standard = setOf("torso", "head", "arm_left", "arm_right", "leg_left", "leg_right")
        var extraIdx = 0
        for (pname in specs.keys) {
            if (pname !in standard) {
                pRot[pname] = if (pname.lowercase().contains("wing")) {
                    sin(t * 7.0f + phase + extraIdx) * 28f
                } else {
                    sin(t * 3.4f + phase + extraIdx * 1.3f) * 14f
                }
                extraIdx++
            }
        }

        // Layer custom keyframes on top
        val kfsArr = sceneChar.optJSONArray("keyframes")
        if (kfsArr != null && kfsArr.length() > 0) {
            val kfs = ArrayList<JSONObject>()
            for (i in 0 until kfsArr.length()) {
                kfsArr.optJSONObject(i)?.let { kfs.add(it) }
            }
            kfs.sortBy { it.optDouble("t", 0.0) }
            if (kfs.isNotEmpty()) {
                var k0 = kfs.first()
                var k1 = kfs.last()
                var u = 0f
                val f = clamp01(frac)
                when {
                    f <= kfs.first().optDouble("t", 0.0).toFloat() -> {
                        k0 = kfs.first(); k1 = k0; u = 0f
                    }
                    f >= kfs.last().optDouble("t", 1.0).toFloat() -> {
                        k0 = kfs.last(); k1 = k0; u = 0f
                    }
                    else -> {
                        for (i in 0 until kfs.size - 1) {
                            val t0 = kfs[i].optDouble("t", 0.0).toFloat()
                            val t1 = kfs[i + 1].optDouble("t", 1.0).toFloat()
                            if (f in t0..t1) {
                                k0 = kfs[i]; k1 = kfs[i + 1]
                                u = smoothstep((f - t0) / max(1e-5f, t1 - t0))
                                break
                            }
                        }
                    }
                }
                if (k0.has("dx") || k1.has("dx")) rdx = lerp(k0.optDouble("dx", k1.optDouble("dx", 0.0)).toFloat(), k1.optDouble("dx", k0.optDouble("dx", 0.0)).toFloat(), u)
                if (k0.has("dy") || k1.has("dy")) rdy = lerp(k0.optDouble("dy", k1.optDouble("dy", 0.0)).toFloat(), k1.optDouble("dy", k0.optDouble("dy", 0.0)).toFloat(), u)
                if (k0.has("rot") || k1.has("rot")) rrot = lerp(k0.optDouble("rot", k1.optDouble("rot", 0.0)).toFloat(), k1.optDouble("rot", k0.optDouble("rot", 0.0)).toFloat(), u)

                val p0 = k0.optJSONObject("parts")
                val p1 = k1.optJSONObject("parts")
                val names = LinkedHashSet<String>()
                p0?.keys()?.forEach { names.add(it) }
                p1?.keys()?.forEach { names.add(it) }
                for (pn in names) {
                    val d0 = p0?.optJSONObject(pn)
                    val d1 = p1?.optJSONObject(pn)
                    if (d0?.has("rot") == true || d1?.has("rot") == true) {
                        val v0 = (d0?.optDouble("rot", d1?.optDouble("rot", 0.0) ?: 0.0) ?: d1?.optDouble("rot", 0.0) ?: 0.0).toFloat()
                        val v1 = (d1?.optDouble("rot", d0?.optDouble("rot", 0.0) ?: 0.0) ?: d0?.optDouble("rot", 0.0) ?: 0.0).toFloat()
                        pRot[pn] = lerp(v0, v1, u)
                    }
                    if (d0?.has("dx") == true || d1?.has("dx") == true || d0?.has("dy") == true || d1?.has("dy") == true) {
                        val x0 = (d0?.optDouble("dx", d1?.optDouble("dx", 0.0) ?: 0.0) ?: d1?.optDouble("dx", 0.0) ?: 0.0).toFloat()
                        val x1 = (d1?.optDouble("dx", d0?.optDouble("dx", 0.0) ?: 0.0) ?: d0?.optDouble("dx", 0.0) ?: 0.0).toFloat()
                        val y0 = (d0?.optDouble("dy", d1?.optDouble("dy", 0.0) ?: 0.0) ?: d1?.optDouble("dy", 0.0) ?: 0.0).toFloat()
                        val y1 = (d1?.optDouble("dy", d0?.optDouble("dy", 0.0) ?: 0.0) ?: d0?.optDouble("dy", 0.0) ?: 0.0).toFloat()
                        pOff[pn] = lerp(x0, x1, u) to lerp(y0, y1, u)
                    }
                }
            }
        }

        val resolved = HashMap<String, Triple<Float, Float, Float>>()
        val visiting = HashSet<String>()

        fun solve(name: String): Triple<Float, Float, Float> {
            resolved[name]?.let { return it }
            val sp = specs[name] ?: return Triple(0f, 0f, rrot)
            if (name in visiting) return Triple(0f, 0f, rrot)
            visiting.add(name)
            val parent = sp.parent
            val (px, py, pang) = if (parent != null && specs.containsKey(parent)) {
                solve(parent)
            } else {
                Triple(rdx, rdy, rrot)
            }
            val off = pOff[name] ?: (0f to 0f)
            val (rx, ry) = rotateVec(sp.pivotX + off.first, sp.pivotY + off.second, pang)
            val res = Triple(px + rx, py + ry, pang + sp.baseRot + (pRot[name] ?: 0f))
            resolved[name] = res
            visiting.remove(name)
            return res
        }

        val bones = specs.values.map { sp ->
            val (wx, wy, wang) = solve(sp.name)
            ResolvedBone(
                name = sp.name,
                shapes = sp.shapes,
                offsetX = wx,
                offsetY = wy,
                angleDeg = wang,
                z = sp.z,
                hasJoint = sp.parent != null
            )
        }.sortedBy { it.z }

        return CharacterPose(rdx, rdy, rrot, bones)
    }
}
