/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara

import android.view.View
import android.view.ViewGroup
import com.android.keyguard.KeyguardSliceView
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Where the clock sits on the lock screen. */
enum class ClockPlacement {
    TOP,
    /** Just above the lock icon or fingerprint sensor, within thumb reach. */
    BOTTOM,
}

/** Default Photoshop Front -> Back layer order (top-level to avoid companion init cycles). */
internal val YAS_DEFAULT_LAYER_ORDER: List<String> = listOf(
    "udfps",
    "shortcuts",
    "charging",
    "notifications",
    "date",
    "depthSubject",
    "clock",
)

/**
 * A user-uploaded custom photo / transparent PNG sticker placed freely on the Lock Screen & AOD
 * canvas, participating directly in the Photoshop Z-order stack as layer `"sticker:<id>"`.
 */
data class LockSticker(
    val id: String,
    val uri: String,
    val offsetXDp: Float = 0f,
    val offsetYDp: Float = 0f,
    val sizeDp: Float = 140f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotationDeg: Float = 0f,
    val opacity: Float = 1f,
    val cornerDp: Float = 0f,
    val showInLock: Boolean = true,
    val showInAod: Boolean = true,
) {
    val layerId: String get() = "sticker:$id"
    val viewTag: String get() = "yas_sticker:$id"
}

/**
 * Continuous lock-screen layout, per-element transform, multi-photo stickers, and Photoshop
 * Z-order layer stack persisted in `Settings.Secure.yasvara_lock_clock_transform`.
 */
data class ClockTransform(
    val biasY: Float = -1f, // < 0 means inherit ClockPlacement.largeClockBias()
    val offsetXDp: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val effect: String = "solid",
    val dateOffsetXDp: Float = 0f,
    val dateOffsetYDp: Float = 0f,
    val notifOffsetYDp: Float = 0f,
    val rotationDeg: Float = 0f,
    val resizeMode: String = "dynamic",
    val dateStyle: String = "stock",
    val offsetYDp: Float = 0f,
    val aodDateStyle: String = "same",
    val layerOrder: List<String> = YAS_DEFAULT_LAYER_ORDER,
    val hiddenLayers: Set<String> = emptySet(),
    val dateScale: Float = 1f,
    val dateRotationDeg: Float = 0f,
    val notifOffsetXDp: Float = 0f,
    val notifScale: Float = 1f,
    val notifRotationDeg: Float = 0f,
    val chargeOffsetXDp: Float = 0f,
    val chargeOffsetYDp: Float = 0f,
    val chargeScale: Float = 1f,
    val chargeRotationDeg: Float = 0f,
    val shortcutScale: Float = 1f,
    val shortcutOffsetYDp: Float = 0f,
    val udfpsScale: Float = 1f,
    val stickers: List<LockSticker> = emptyList(),
    val showAlarm: Boolean = true,
    val aodCustomClock: Boolean = false,
    val aodOffsetXDp: Float = 0f,
    val aodOffsetYDp: Float = 0f,
    val aodScaleX: Float = 1f,
    val aodScaleY: Float = 1f,
    val aodRotationDeg: Float = 0f,
    val aodCustomDate: Boolean = false,
    val aodDateOffsetXDp: Float = 0f,
    val aodDateOffsetYDp: Float = 0f,
    val aodDateScale: Float = 1f,
    val aodDateRotationDeg: Float = 0f,
    val aodNotifOffsetXDp: Float = 0f,
    val aodNotifOffsetYDp: Float = 0f,
    val aodNotifScale: Float = 1f,
    val aodNotifRotationDeg: Float = 0f,
    val clockColor: Int = 0,
    val dateColor: Int = 0,
    val chargeColor: Int = 0,
    val udfpsColor: Int = 0,
    val groups: List<List<String>> = emptyList(),
) {
    /**
     * Smoothly interpolates clock and/or date position, scale, and rotation between Lock Screen
     * (`doze = 0f`) and independent Custom AOD (`doze = 1f`) when [aodCustomClock] or
     * [aodCustomDate] is enabled.
     */
    fun interpolatedForDoze(doze: Float): ClockTransform {
        if (!aodCustomClock && !aodCustomDate) return this
        val raw = doze.coerceIn(0f, 1f)
        if (raw <= 0.001f) return this
        val t = raw * raw * (3f - 2f * raw)
        return copy(
            offsetXDp = if (aodCustomClock) offsetXDp + (aodOffsetXDp - offsetXDp) * t else offsetXDp,
            offsetYDp = if (aodCustomClock) offsetYDp + (aodOffsetYDp - offsetYDp) * t else offsetYDp,
            scaleX = if (aodCustomClock) scaleX + (aodScaleX - scaleX) * t else scaleX,
            scaleY = if (aodCustomClock) scaleY + (aodScaleY - scaleY) * t else scaleY,
            rotationDeg = if (aodCustomClock) rotationDeg + (aodRotationDeg - rotationDeg) * t else rotationDeg,
            dateOffsetXDp = if (aodCustomDate) dateOffsetXDp + (aodDateOffsetXDp - dateOffsetXDp) * t else dateOffsetXDp,
            dateOffsetYDp = if (aodCustomDate) dateOffsetYDp + (aodDateOffsetYDp - dateOffsetYDp) * t else dateOffsetYDp,
            dateScale = if (aodCustomDate) dateScale + (aodDateScale - dateScale) * t else dateScale,
            dateRotationDeg = if (aodCustomDate) dateRotationDeg + (aodDateRotationDeg - dateRotationDeg) * t else dateRotationDeg,
        )
    }

    fun effectiveBiasY(fallback: ClockPlacement): Float =
        if (biasY in 0f..1f) biasY else if (fallback == ClockPlacement.BOTTOM) 1f else 0.5f

    fun isIdentity(): Boolean =
        biasY < 0f &&
            offsetXDp == 0f &&
            offsetYDp == 0f &&
            scaleX == 1f &&
            scaleY == 1f &&
            effect == "solid" &&
            dateOffsetXDp == 0f &&
            dateOffsetYDp == 0f &&
            dateScale == 1f &&
            dateRotationDeg == 0f &&
            notifOffsetXDp == 0f &&
            notifOffsetYDp == 0f &&
            notifScale == 1f &&
            notifRotationDeg == 0f &&
            chargeOffsetXDp == 0f &&
            chargeOffsetYDp == 0f &&
            chargeScale == 1f &&
            chargeRotationDeg == 0f &&
            shortcutScale == 1f &&
            shortcutOffsetYDp == 0f &&
            udfpsScale == 1f &&
            rotationDeg == 0f &&
            resizeMode == "dynamic" &&
            dateStyle == "stock" &&
            aodDateStyle == "same" &&
            layerOrder == YAS_DEFAULT_LAYER_ORDER &&
            hiddenLayers.isEmpty() &&
            stickers.isEmpty() &&
            showAlarm &&
            !aodCustomClock &&
            !aodCustomDate &&
            aodNotifOffsetXDp == 0f &&
            aodNotifOffsetYDp == 0f &&
            aodNotifScale == 1f &&
            aodNotifRotationDeg == 0f &&
            clockColor == 0 &&
            dateColor == 0 &&
            chargeColor == 0 &&
            udfpsColor == 0 &&
            groups.isEmpty()

    fun toJsonString(): String =
        JSONObject()
            .apply {
                if (biasY in 0f..1f) put("by", biasY.toDouble())
                put("ox", offsetXDp.toDouble())
                if (offsetYDp != 0f) put("oy", offsetYDp.toDouble())
                put("sx", scaleX.toDouble())
                put("sy", scaleY.toDouble())
                put("ef", effect)
                if (dateOffsetXDp != 0f) {
                    put("dox", dateOffsetXDp.toDouble())
                    put("dx", dateOffsetXDp.toDouble())
                }
                if (dateOffsetYDp != 0f) {
                    put("doy", dateOffsetYDp.toDouble())
                    put("dy", dateOffsetYDp.toDouble())
                }
                if (dateScale != 1f) put("dsc", dateScale.toDouble())
                if (dateRotationDeg != 0f) put("drot", dateRotationDeg.toDouble())
                if (notifOffsetXDp != 0f) put("nox", notifOffsetXDp.toDouble())
                if (notifOffsetYDp != 0f) {
                    put("noy", notifOffsetYDp.toDouble())
                    put("ny", notifOffsetYDp.toDouble())
                }
                if (notifScale != 1f) put("nsc", notifScale.toDouble())
                if (notifRotationDeg != 0f) put("nrot", notifRotationDeg.toDouble())
                if (chargeOffsetXDp != 0f) put("cox", chargeOffsetXDp.toDouble())
                if (chargeOffsetYDp != 0f) put("coy", chargeOffsetYDp.toDouble())
                if (chargeScale != 1f) put("csc", chargeScale.toDouble())
                if (chargeRotationDeg != 0f) put("crot", chargeRotationDeg.toDouble())
                if (shortcutScale != 1f) put("ssc", shortcutScale.toDouble())
                if (shortcutOffsetYDp != 0f) put("soy", shortcutOffsetYDp.toDouble())
                if (udfpsScale != 1f) put("usc", udfpsScale.toDouble())
                if (rotationDeg != 0f) put("rot", rotationDeg.toDouble())
                if (resizeMode != "dynamic") put("rm", resizeMode)
                if (dateStyle != "stock") put("ds", dateStyle)
                if (aodDateStyle != "same") put("ads", aodDateStyle)
                if (layerOrder != YAS_DEFAULT_LAYER_ORDER || stickers.isNotEmpty()) {
                    put("z", JSONArray(layerOrder))
                }
                if (hiddenLayers.isNotEmpty()) {
                    put("hid", JSONArray(hiddenLayers.toList()))
                }
                if (stickers.isNotEmpty()) {
                    val arr = JSONArray()
                    for (s in stickers) {
                        arr.put(
                            JSONObject().apply {
                                put("id", s.id)
                                put("u", s.uri)
                                if (s.offsetXDp != 0f) put("ox", s.offsetXDp.toDouble())
                                if (s.offsetYDp != 0f) put("oy", s.offsetYDp.toDouble())
                                if (s.sizeDp != 140f) put("sz", s.sizeDp.toDouble())
                                if (s.scaleX != 1f) put("sx", s.scaleX.toDouble())
                                if (s.scaleY != 1f) put("sy", s.scaleY.toDouble())
                                if (s.rotationDeg != 0f) put("rot", s.rotationDeg.toDouble())
                                if (s.opacity != 1f) put("op", s.opacity.toDouble())
                                if (s.cornerDp != 0f) put("cr", s.cornerDp.toDouble())
                                if (!s.showInLock) put("lk", false)
                                if (!s.showInAod) put("ad", false)
                            }
                        )
                    }
                    put("stks", arr)
                }
                if (!showAlarm) put("alm", false)
                if (aodCustomClock) {
                    put("act", true)
                    if (aodOffsetXDp != 0f) put("aox", aodOffsetXDp.toDouble())
                    if (aodOffsetYDp != 0f) put("aoy", aodOffsetYDp.toDouble())
                    if (aodScaleX != 1f) put("asx", aodScaleX.toDouble())
                    if (aodScaleY != 1f) put("asy", aodScaleY.toDouble())
                    if (aodRotationDeg != 0f) put("arot", aodRotationDeg.toDouble())
                }
                if (aodCustomDate) {
                    put("adt", true)
                    if (aodDateOffsetXDp != 0f) put("adox", aodDateOffsetXDp.toDouble())
                    if (aodDateOffsetYDp != 0f) put("adoy", aodDateOffsetYDp.toDouble())
                    if (aodDateScale != 1f) put("adsc", aodDateScale.toDouble())
                    if (aodDateRotationDeg != 0f) put("adrot", aodDateRotationDeg.toDouble())
                }
                if (aodNotifOffsetXDp != 0f) put("anox", aodNotifOffsetXDp.toDouble())
                if (aodNotifOffsetYDp != 0f) put("anoy", aodNotifOffsetYDp.toDouble())
                if (aodNotifScale != 1f) put("ansc", aodNotifScale.toDouble())
                if (aodNotifRotationDeg != 0f) put("anrot", aodNotifRotationDeg.toDouble())
                if (clockColor != 0) put("cc", clockColor)
                if (dateColor != 0) put("dc", dateColor)
                if (chargeColor != 0) put("chc", chargeColor)
                if (udfpsColor != 0) put("uc", udfpsColor)
                if (groups.isNotEmpty()) {
                    val gArr = JSONArray()
                    for (g in groups) {
                        if (g.size >= 2) gArr.put(JSONArray(g))
                    }
                    if (gArr.length() > 0) put("grps", gArr)
                }
            }
            .toString()

    companion object {
        val DEFAULT = ClockTransform()
        private val EFFECTS = setOf("solid", "blend", "overlap", "gradient", "glass")
        private val RESIZE_MODES = setOf("dynamic", "stretch")
        private val DATE_STYLES = setOf("stock", "full", "pill", "stacked", "slash", "mono", "hidden")
        private val AOD_DATE_STYLES =
            setOf("same", "stock", "full", "pill", "stacked", "slash", "mono", "hidden")
        private val KNOWN_LAYERS = YAS_DEFAULT_LAYER_ORDER.toSet() + "status_bar"

        private const val TAG_LAST_YAS_TY = 0x7F590001
        private const val TAG_LAST_YAS_EFFECT = 0x7F590005

        private fun setPivotIfChanged(v: View, px: Float, py: Float) {
            if (abs(v.pivotX - px) > 0.01f) v.pivotX = px
            if (abs(v.pivotY - py) > 0.01f) v.pivotY = py
        }

        private fun setScaleIfChanged(v: View, sx: Float, sy: Float) {
            if (abs(v.scaleX - sx) > 0.0005f) v.scaleX = sx
            if (abs(v.scaleY - sy) > 0.0005f) v.scaleY = sy
        }

        private fun setTranslationIfChanged(v: View, tx: Float, ty: Float) {
            if (abs(v.translationX - tx) > 0.01f) v.translationX = tx
            if (abs(v.translationY - ty) > 0.01f) v.translationY = ty
        }

        private fun setRotationIfChanged(v: View, deg: Float) {
            if (abs(v.rotation - deg) > 0.01f) v.rotation = deg
        }

        private fun setAlphaIfChanged(v: View, a: Float) {
            if (abs(v.alpha - a) > 0.001f) v.alpha = a
        }

        fun clearEffectIfNeeded(v: View) {
            if (v.getTag(TAG_LAST_YAS_EFFECT) != null) {
                v.setTag(TAG_LAST_YAS_EFFECT, null)
                v.setRenderEffect(null)
            }
        }

        private fun readStringList(j: JSONObject, key: String): List<String>? {
            if (!j.has(key)) return null
            val arr = j.optJSONArray(key)
            if (arr != null) {
                val out = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotEmpty()) out.add(s)
                }
                return out
            }
            val raw = j.optString(key, "").trim()
            if (raw.isEmpty()) return emptyList()
            return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }

        private fun parseStickers(j: JSONObject): List<LockSticker> {
            val arr = j.optJSONArray("stks") ?: return emptyList()
            val out = ArrayList<LockSticker>(arr.length().coerceAtMost(12))
            for (i in 0 until arr.length().coerceAtMost(12)) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                val uri = o.optString("u", "").trim()
                if (id.isEmpty() || uri.isEmpty()) continue
                out.add(
                    LockSticker(
                        id = id,
                        uri = uri,
                        offsetXDp = o.optDouble("ox", 0.0).toFloat().coerceIn(-240f, 240f),
                        offsetYDp = o.optDouble("oy", 0.0).toFloat().coerceIn(-460f, 460f),
                        sizeDp = o.optDouble("sz", 140.0).toFloat().coerceIn(48f, 360f),
                        scaleX = o.optDouble("sx", 1.0).toFloat().coerceIn(0.30f, 3.0f),
                        scaleY = o.optDouble("sy", 1.0).toFloat().coerceIn(0.30f, 3.0f),
                        rotationDeg = o.optDouble("rot", 0.0).toFloat().coerceIn(-180f, 180f),
                        opacity = o.optDouble("op", 1.0).toFloat().coerceIn(0.10f, 1.0f),
                        cornerDp = o.optDouble("cr", 0.0).toFloat().coerceIn(0f, 999f),
                        showInLock = o.optBoolean("lk", true),
                        showInAod = o.optBoolean("ad", true),
                    )
                )
            }
            return out
        }

        private fun normalizeLayerOrder(
            raw: List<String>?,
            stickers: List<LockSticker> = emptyList(),
        ): List<String> {
            val stickerIds = stickers.map { it.layerId }.toSet()
            val valid = KNOWN_LAYERS + stickerIds
            val seen = LinkedHashSet<String>(valid.size)
            if (raw != null) {
                for (item in raw) {
                    if (item in valid) seen.add(item)
                }
            }
            val defaultAll =
                if (stickerIds.isEmpty()) YAS_DEFAULT_LAYER_ORDER
                else buildList {
                    add("udfps")
                    add("shortcuts")
                    for (s in stickers) add(s.layerId)
                    for (base in YAS_DEFAULT_LAYER_ORDER) {
                        if (base != "udfps" && base != "shortcuts") add(base)
                    }
                }
            for (fallback in defaultAll) {
                seen.add(fallback)
            }
            return seen.toList()
        }

        fun parse(raw: String?): ClockTransform {
            if (raw.isNullOrBlank()) return DEFAULT
            return try {
                val j = JSONObject(raw)
                val by =
                    if (j.has("by")) j.optDouble("by", -1.0).toFloat().coerceIn(0f, 1f) else -1f
                val ox = j.optDouble("ox", 0.0).toFloat().coerceIn(-240f, 240f)
                val oy = j.optDouble("oy", 0.0).toFloat().coerceIn(-420f, 600f)
                val sx = j.optDouble("sx", 1.0).toFloat().coerceIn(0.35f, 3.00f)
                val sy = j.optDouble("sy", 1.0).toFloat().coerceIn(0.35f, 4.60f)
                val rawEf = if (j.has("ef")) j.optString("ef", "solid") else j.optString("eff", "solid")
                val ef = rawEf.takeIf { it in EFFECTS } ?: "solid"
                val dox =
                    (if (j.has("dox")) j.optDouble("dox", 0.0) else j.optDouble("dx", 0.0))
                        .toFloat()
                        .coerceIn(-220f, 220f)
                val doy =
                    (if (j.has("doy")) j.optDouble("doy", 0.0) else j.optDouble("dy", 0.0))
                        .toFloat()
                        .coerceIn(-280f, 520f)
                val dsc = j.optDouble("dsc", 1.0).toFloat().coerceIn(0.55f, 2.0f)
                val drot = j.optDouble("drot", 0.0).toFloat().coerceIn(-35f, 35f)
                val nox = j.optDouble("nox", 0.0).toFloat().coerceIn(-200f, 200f)
                val noy =
                    (if (j.has("noy")) j.optDouble("noy", 0.0) else j.optDouble("ny", 0.0))
                        .toFloat()
                        .coerceIn(-240f, 420f)
                val nsc = j.optDouble("nsc", 1.0).toFloat().coerceIn(0.65f, 1.35f)
                val nrot = j.optDouble("nrot", 0.0).toFloat().coerceIn(-15f, 15f)
                val cox = j.optDouble("cox", 0.0).toFloat().coerceIn(-200f, 200f)
                val coy = j.optDouble("coy", 0.0).toFloat().coerceIn(-400f, 200f)
                val csc = j.optDouble("csc", 1.0).toFloat().coerceIn(0.65f, 1.6f)
                val crot = j.optDouble("crot", 0.0).toFloat().coerceIn(-20f, 20f)
                val ssc = j.optDouble("ssc", 1.0).toFloat().coerceIn(0.7f, 1.4f)
                val soy = j.optDouble("soy", 0.0).toFloat().coerceIn(-240f, 120f)
                val usc = j.optDouble("usc", 1.0).toFloat().coerceIn(0.75f, 1.35f)
                val rot = j.optDouble("rot", 0.0).toFloat().coerceIn(-180f, 180f)
                val rm = j.optString("rm", "dynamic").takeIf { it in RESIZE_MODES } ?: "dynamic"
                val ds = j.optString("ds", "stock").takeIf { it in DATE_STYLES } ?: "stock"
                val ads = j.optString("ads", "same").takeIf { it in AOD_DATE_STYLES } ?: "same"
                val stickers = parseStickers(j)
                val validLayers = KNOWN_LAYERS + stickers.map { it.layerId }
                val layerOrder = normalizeLayerOrder(readStringList(j, "z"), stickers)
                val hiddenLayers =
                    (readStringList(j, "hid") ?: emptyList()).filterTo(LinkedHashSet()) {
                        it in validLayers
                    }
                val showAlarm = j.optBoolean("alm", true)
                val aodCustomClock = j.optBoolean("act", false)
                val aox = j.optDouble("aox", 0.0).toFloat().coerceIn(-240f, 240f)
                val aoy = j.optDouble("aoy", 0.0).toFloat().coerceIn(-420f, 600f)
                val asx = j.optDouble("asx", 1.0).toFloat().coerceIn(0.35f, 3.00f)
                val asy = j.optDouble("asy", 1.0).toFloat().coerceIn(0.35f, 4.60f)
                val arot = j.optDouble("arot", 0.0).toFloat().coerceIn(-180f, 180f)
                val aodCustomDate = j.optBoolean("adt", false)
                val adox = j.optDouble("adox", 0.0).toFloat().coerceIn(-220f, 220f)
                val adoy = j.optDouble("adoy", 0.0).toFloat().coerceIn(-280f, 520f)
                val adsc = j.optDouble("adsc", 1.0).toFloat().coerceIn(0.55f, 2.0f)
                val adrot = j.optDouble("adrot", 0.0).toFloat().coerceIn(-35f, 35f)
                val anox = j.optDouble("anox", 0.0).toFloat().coerceIn(-220f, 220f)
                val anoy = j.optDouble("anoy", 0.0).toFloat().coerceIn(-320f, 520f)
                val ansc = j.optDouble("ansc", 1.0).toFloat().coerceIn(0.60f, 2.0f)
                val anrot = j.optDouble("anrot", 0.0).toFloat().coerceIn(-35f, 35f)
                val clockColor = j.optInt("cc", 0)
                val dateColor = j.optInt("dc", 0)
                val chargeColor = j.optInt("chc", 0)
                val udfpsColor = j.optInt("uc", 0)
                val groups = buildList<List<String>> {
                    val gArr = j.optJSONArray("grps")
                    if (gArr != null) {
                        for (i in 0 until gArr.length().coerceAtMost(8)) {
                            val sub = gArr.optJSONArray(i) ?: continue
                            val members = mutableListOf<String>()
                            for (k in 0 until sub.length()) {
                                val id = sub.optString(k, "").trim()
                                if (id in validLayers && id !in members) members.add(id)
                            }
                            if (members.size >= 2) add(members)
                        }
                    }
                }
                ClockTransform(
                    biasY = by,
                    offsetXDp = ox,
                    scaleX = sx,
                    scaleY = sy,
                    effect = ef,
                    dateOffsetXDp = dox,
                    dateOffsetYDp = doy,
                    notifOffsetYDp = noy,
                    rotationDeg = rot,
                    resizeMode = rm,
                    dateStyle = ds,
                    offsetYDp = oy,
                    aodDateStyle = ads,
                    layerOrder = layerOrder,
                    hiddenLayers = hiddenLayers,
                    dateScale = dsc,
                    dateRotationDeg = drot,
                    notifOffsetXDp = nox,
                    notifScale = nsc,
                    notifRotationDeg = nrot,
                    chargeOffsetXDp = cox,
                    chargeOffsetYDp = coy,
                    chargeScale = csc,
                    chargeRotationDeg = crot,
                    shortcutScale = ssc,
                    shortcutOffsetYDp = soy,
                    udfpsScale = usc,
                    stickers = stickers,
                    showAlarm = showAlarm,
                    aodCustomClock = aodCustomClock,
                    aodOffsetXDp = aox,
                    aodOffsetYDp = aoy,
                    aodScaleX = asx,
                    aodScaleY = asy,
                    aodRotationDeg = arot,
                    aodCustomDate = aodCustomDate,
                    aodDateOffsetXDp = adox,
                    aodDateOffsetYDp = adoy,
                    aodDateScale = adsc,
                    aodDateRotationDeg = adrot,
                    aodNotifOffsetXDp = anox,
                    aodNotifOffsetYDp = anoy,
                    aodNotifScale = ansc,
                    aodNotifRotationDeg = anrot,
                    clockColor = clockColor,
                    dateColor = dateColor,
                    chargeColor = chargeColor,
                    udfpsColor = udfpsColor,
                    groups = groups,
                )
            } catch (_: JSONException) {
                DEFAULT
            }
        }

        fun clockTxPx(t: ClockTransform, density: Float): Float = t.offsetXDp * density

        /** Free vertical translation for the large clock (-280dp..+520dp, no upward ceiling). */
        fun largeClockTyPx(t: ClockTransform, density: Float): Float = t.offsetYDp * density

        /** Free vertical translation for the small clock. */
        fun smallClockTyPx(t: ClockTransform, density: Float): Float {
            val biasShift =
                if (t.biasY in 0f..1f) ((t.biasY - 0.25f) * 480f * density) else 0f
            return biasShift + t.offsetYDp * density
        }

        /** Preserves any non-Yasvara base `translationY` while replacing Yasvara `offsetYDp`. */
        fun computeLargeClockTyPreservingBase(v: View, t: ClockTransform, density: Float): Float {
            val prevYas = (v.getTag(TAG_LAST_YAS_TY) as? Float) ?: 0f
            val baseTy = v.translationY - prevYas
            val nextYas = largeClockTyPx(t, density)
            v.setTag(TAG_LAST_YAS_TY, nextYas)
            return baseTy + nextYas
        }

        fun recordAppliedLargeClockTy(v: View, t: ClockTransform, density: Float) {
            v.setTag(TAG_LAST_YAS_TY, largeClockTyPx(t, density))
        }

        fun applyDateStyle(v: View, style: String, aodStyle: String = "same") {
            if (v is KeyguardSliceView) {
                v.setYasDateStyle(style)
                v.setYasAodDateStyle(aodStyle)
            }
        }

        /** Single authoritative clock visual applicator shared across Lock Screen and Preview. */
        fun applyClockVisuals(
            v: View,
            t: ClockTransform,
            baseScaleX: Float = 1f,
            baseScaleY: Float = 1f,
            txPx: Float = 0f,
            tyPx: Float = 0f,
            applyAlpha: Boolean = true,
            baseAlpha: Float = 1f,
        ) {
            val d = v.resources.displayMetrics.density
            if (v.width > 0 && v.height > 0) {
                setPivotIfChanged(v, v.width * 0.5f, v.height * 0.5f)
            }
            val dynamic = t.resizeMode == "dynamic"
            val isYasClock = v is org.yasvara.clocks.ClockFaceView
            if (isYasClock) {
                val cv = v as org.yasvara.clocks.ClockFaceView
                cv.customColorOverride = t.clockColor
                cv.setDynamicTransform(t.scaleX, t.scaleY, dynamic, t.effect)
            } else if (t.clockColor != 0) {
                applyRecursiveTextColor(v, t.clockColor)
            }
            if (isYasClock && dynamic) {
                val cv = v as org.yasvara.clocks.ClockFaceView
                setScaleIfChanged(
                    v,
                    baseScaleX * cv.dynamicOverflowScaleX,
                    baseScaleY * cv.dynamicOverflowScaleY,
                )
            } else {
                setScaleIfChanged(v, baseScaleX * t.scaleX, baseScaleY * t.scaleY)
            }
            setTranslationIfChanged(v, txPx, tyPx)
            setRotationIfChanged(v, t.rotationDeg)

            val isHidden = "clock" in t.hiddenLayers
            val effAlpha = if (isHidden) 0f else effectAlpha(t.effect)
            if (applyAlpha || isHidden) {
                setAlphaIfChanged(v, baseAlpha * effAlpha)
            }
            val isGlassDesign =
                isYasClock &&
                    (v as org.yasvara.clocks.ClockFaceView).design.id.startsWith("YAS_GLASS")
            val effKey =
                if (t.effect == "solid" || (t.effect == "glass" && isGlassDesign)) null
                else "${t.effect}:$isGlassDesign"
            if (v.getTag(TAG_LAST_YAS_EFFECT) != effKey) {
                v.setTag(TAG_LAST_YAS_EFFECT, effKey)
                v.setRenderEffect(
                    if (effKey == null) null
                    else buildEffectRender(t.effect, d, isGlassDesign = isGlassDesign)
                )
            }
        }

        private fun applyRecursiveTextColor(view: View, color: Int) {
            if (view is android.widget.TextView) {
                if (view.currentTextColor != color) view.setTextColor(color)
            } else if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    applyRecursiveTextColor(view.getChildAt(i), color)
                }
            }
        }

        fun effectAlpha(effect: String): Float =
            when (effect) {
                "blend" -> 0.66f
                "overlap" -> 0.88f
                "glass" -> 0.84f
                else -> 1f
            }

        private fun buildEffectRender(
            effect: String,
            density: Float,
            isGlassDesign: Boolean,
        ): android.graphics.RenderEffect? =
            when (effect) {
                "gradient" ->
                    android.graphics.RenderEffect.createColorFilterEffect(
                        android.graphics.PorterDuffColorFilter(
                            0x3360A5FA,
                            android.graphics.PorterDuff.Mode.SRC_ATOP,
                        )
                    )
                "overlap" ->
                    android.graphics.RenderEffect.createOffsetEffect(3f * density, 2f * density)
                "glass" ->
                    if (isGlassDesign) {
                        null
                    } else {
                        val matrix =
                            android.graphics.ColorMatrix(
                                floatArrayOf(
                                    0.86f, 0f, 0f, 0f, 44f,
                                    0f, 0.90f, 0f, 0f, 52f,
                                    0f, 0f, 0.98f, 0f, 64f,
                                    0f, 0f, 0f, 0.88f, 0f,
                                )
                            )
                        android.graphics.RenderEffect.createColorFilterEffect(
                            android.graphics.ColorMatrixColorFilter(matrix)
                        )
                    }
                else -> null
            }
    }
}
