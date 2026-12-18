/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Rect
import android.net.Uri
import android.os.UserHandle
import android.provider.Settings
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import com.android.keyguard.KeyguardSliceView
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.keyguard.domain.interactor.KeyguardBlueprintInteractor
import com.android.systemui.keyguard.ui.view.KeyguardRootView
import com.android.systemui.keyguard.ui.view.layout.blueprints.transitions.IntraBlueprintTransition
import com.android.systemui.res.R
import com.android.systemui.shared.R as sharedR
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.util.settings.SettingsProxyExt.observerFlow
import dagger.Lazy
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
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
private val YAS_DEFAULT_LAYER_ORDER: List<String> = listOf(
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
            // Place any newly added stickers near the front (right after udfps/shortcuts) by default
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

        /**
         * Free vertical translation for the small clock: combines unconstrained `offsetYDp`
         * with full-range `biasY` (removing the legacy -41.6dp upward cap).
         */
        fun smallClockTyPx(t: ClockTransform, density: Float): Float {
            val biasShift =
                if (t.biasY in 0f..1f) ((t.biasY - 0.25f) * 480f * density) else 0f
            return biasShift + t.offsetYDp * density
        }

        /**
         * Preserves any non-Yasvara base `translationY` (such as AOD burn-in shift) while
         * replacing the previously applied Yasvara `offsetYDp` cleanly with zero per-frame drift.
         */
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

        /**
         * Single authoritative visual applicator shared across real Lock Screen (`AodBurnInLayer`,
         * `KeyguardRootViewBinder`, `KeyguardBlueprintViewBinder`) and Preview
         * (`KeyguardPreviewClockViewBinder`) so both stay 100% identical frame-for-frame.
         */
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
                cv.setDynamicTransform(
                    t.scaleX,
                    t.scaleY,
                    dynamic,
                    t.effect,
                )
            } else if (t.clockColor != 0) {
                applyRecursiveTextColor(v, t.clockColor)
            }
            if (isYasClock && dynamic) {
                val cv = v as org.yasvara.clocks.ClockFaceView
                setScaleIfChanged(v, baseScaleX * cv.dynamicOverflowScaleX, baseScaleY * cv.dynamicOverflowScaleY)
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
                    (v as org.yasvara.clocks.ClockFaceView).design.id == "YAS_GLASS_STRETCH"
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
                        // Universal Liquid Glass frosted highlight tint for any clock face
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

/**
 * The user's arrangement of the lock screen (see docs/specs/0001, placement). Sections read it
 * when they build their constraints, and a change re-applies the keyguard blueprint so the
 * elements animate to their new places.
 */
@SysUISingleton
class LockLayout
@Inject
constructor(
    private val secureSettings: SecureSettings,
    private val safeMode: LockSafeMode,
    private val blueprintInteractor: Lazy<KeyguardBlueprintInteractor>,
    @Application private val scope: CoroutineScope,
    @Background private val background: CoroutineDispatcher,
) : CoreStartable {

    val clockPlacement: StateFlow<ClockPlacement> =
        merge(
                secureSettings.observerFlow(UserHandle.USER_ALL, KEY_CLOCK_PLACEMENT).map { Unit },
                safeMode.isActiveFlow.drop(1).map { Unit },
            )
            .map { readClockPlacement() }
            .flowOn(background)
            .stateIn(scope, SharingStarted.Eagerly, readClockPlacement())

    val clockTransform: StateFlow<ClockTransform> =
        merge(
                secureSettings.observerFlow(UserHandle.USER_ALL, KEY_CLOCK_TRANSFORM).map { Unit },
                safeMode.isActiveFlow.drop(1).map { Unit },
            )
            .map { readClockTransform() }
            .flowOn(background)
            .stateIn(scope, SharingStarted.Eagerly, readClockTransform())

    override fun start() {
        liveTransform.value = clockTransform.value
        scope.launch {
            clockTransform.collect { liveTransform.value = it }
        }
        scope.launch {
            combine(clockPlacement, clockTransform) { p, t -> p to t }.drop(1).collect { refresh() }
        }
        // A clock face places itself when constraints are built; a restyle that moves it (such
        // as the small clock's size or alignment) needs them built again.
        scope.launch {
            secureSettings
                .observerFlow(UserHandle.USER_ALL, Settings.Secure.LOCK_SCREEN_CUSTOM_CLOCK_FACE)
                .flowOn(background)
                .collect { refresh() }
        }
    }

    private fun refresh() {
        blueprintInteractor.get().refreshBlueprint(IntraBlueprintTransition.Type.DefaultTransition)
    }

    private fun readClockPlacement(): ClockPlacement {
        if (safeMode.isActive) return ClockPlacement.TOP
        val raw = secureSettings.getIntForUser(KEY_CLOCK_PLACEMENT, 0, UserHandle.USER_CURRENT)
        return ClockPlacement.entries.getOrElse(raw) { ClockPlacement.TOP }
    }

    private fun readClockTransform(): ClockTransform {
        if (safeMode.isActive) return ClockTransform.DEFAULT
        return ClockTransform.parse(
            secureSettings.getStringForUser(KEY_CLOCK_TRANSFORM, UserHandle.USER_CURRENT)
        )
    }

    companion object {
        const val KEY_CLOCK_PLACEMENT = "yasvara_lock_clock_placement"
        const val KEY_CLOCK_TRANSFORM = "yasvara_lock_clock_transform"

        /** Default Photoshop Front -> Back layer order for the lock screen canvas. */
        val DEFAULT_LAYER_ORDER: List<String> = YAS_DEFAULT_LAYER_ORDER

        private const val TAG_YAS_HIDDEN = 0x7F590002
        private const val TAG_LAST_YAS_CHARGE_COLOR = 0x7F590006
        private const val TAG_LAST_YAS_UDFPS_COLOR = 0x7F590007

        private val DATE_VIEW_IDS = intArrayOf(
            R.id.keyguard_slice_view,
            sharedR.id.date_smartspace_view,
            sharedR.id.date_smartspace_view_large,
            sharedR.id.weather_smartspace_view_large,
            sharedR.id.bc_smartspace_view,
        )

        /** Live static state flow observed directly by KeyguardRootViewBinder at 120 Hz. */
        val liveTransform = MutableStateFlow(ClockTransform.DEFAULT)

        /** Live doze amount (0 awake .. 1 full AOD) updated continuously by ClockEventController & DepthSubjectSection. */
        val liveDozeAmount = MutableStateFlow(0f)

        /** Authoritative live transform already smoothly interpolated for current AOD doze amount. */
        val effectiveLiveTransform: ClockTransform
            get() = liveTransform.value.interpolatedForDoze(liveDozeAmount.value)

        /** True when the user chose to hide the top status bar on the Lock Screen. */
        @JvmStatic
        fun isLockStatusBarHidden(): Boolean = "status_bar" in liveTransform.value.hiddenLayers

        /** Vertical bias of the large clock between the top of the screen and the lock icon. */
        fun ClockPlacement.largeClockBias() = if (this == ClockPlacement.BOTTOM) 1f else 0.5f

        private fun applyHiddenState(v: View, hidden: Boolean) {
            if (hidden) {
                if (v.visibility == View.VISIBLE || v.getTag(TAG_YAS_HIDDEN) == java.lang.Boolean.TRUE) {
                    v.setTag(TAG_YAS_HIDDEN, java.lang.Boolean.TRUE)
                    if (v.visibility != View.INVISIBLE) {
                        v.visibility = View.INVISIBLE
                    }
                }
            } else if (v.getTag(TAG_YAS_HIDDEN) == java.lang.Boolean.TRUE) {
                v.setTag(TAG_YAS_HIDDEN, null)
                v.visibility = View.VISIBLE
            }
        }

        private fun updateSlicePivot(sliceView: KeyguardSliceView) {
            if (sliceView.width <= 0 || sliceView.height <= 0) return
            val contentBounds = sliceView.computeVisibleContentBoundsLocal()
            val targetPx =
                if (!contentBounds.isEmpty) contentBounds.centerX() else sliceView.width * 0.5f
            val targetPy =
                if (!contentBounds.isEmpty) contentBounds.centerY() else sliceView.height * 0.5f
            if (abs(sliceView.pivotX - targetPx) > 0.01f) sliceView.pivotX = targetPx
            if (abs(sliceView.pivotY - targetPy) > 0.01f) sliceView.pivotY = targetPy
        }

        @JvmStatic
        @JvmOverloads
        fun applyDateTransform(
            root: ViewGroup,
            transform: ClockTransform,
            baseTxPx: Float = 0f,
            baseTyPx: Float = 0f,
            aodDateStyleOverride: String? = null,
        ) {
            val d = root.resources.displayMetrics.density
            val tx = baseTxPx + transform.dateOffsetXDp * d
            val ty = baseTyPx + transform.dateOffsetYDp * d
            val hidden = "date" in transform.hiddenLayers
            val savedAod = com.android.systemui.yasvara.effects.YasSystemEffectsPolicy.currentAod
            val effectiveAodStyle =
                aodDateStyleOverride
                    ?: savedAod.dateStyle.takeIf { it.isNotBlank() && it != "same" }
                    ?: transform.aodDateStyle
            for (id in DATE_VIEW_IDS) {
                val dv = root.findViewById<View>(id) ?: continue
                if (dv is KeyguardSliceView) {
                    dv.setYasShowAlarm(transform.showAlarm)
                    dv.setYasDateColor(transform.dateColor)
                    dv.setYasAodColor(savedAod.accentColor)
                    dv.setYasDateStyle(transform.dateStyle)
                    dv.setYasAodDateStyle(effectiveAodStyle)
                    updateSlicePivot(dv)
                } else if (dv.width > 0 && dv.height > 0) {
                    val px = dv.width * 0.5f
                    val py = dv.height * 0.5f
                    if (abs(dv.pivotX - px) > 0.01f) dv.pivotX = px
                    if (abs(dv.pivotY - py) > 0.01f) dv.pivotY = py
                }
                if (abs(dv.translationX - tx) > 0.01f) dv.translationX = tx
                if (abs(dv.translationY - ty) > 0.01f) dv.translationY = ty
                if (abs(dv.scaleX - transform.dateScale) > 0.0005f) dv.scaleX = transform.dateScale
                if (abs(dv.scaleY - transform.dateScale) > 0.0005f) dv.scaleY = transform.dateScale
                if (abs(dv.rotation - transform.dateRotationDeg) > 0.01f) dv.rotation = transform.dateRotationDeg
                applyHiddenState(dv, hidden)
            }
        }

        private fun tintTextChildren(v: View, color: Int) {
            if (v is android.widget.TextView) {
                if (v.currentTextColor != color) v.setTextColor(color)
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    tintTextChildren(v.getChildAt(i), color)
                }
            }
        }

        @JvmStatic
        fun applyChargingTransform(chargeView: View?, transform: ClockTransform) {
            if (chargeView == null) return
            val d = chargeView.resources.displayMetrics.density
            if (chargeView.width > 0 && chargeView.height > 0) {
                val px = chargeView.width * 0.5f
                val py = chargeView.height * 0.5f
                if (abs(chargeView.pivotX - px) > 0.01f) chargeView.pivotX = px
                if (abs(chargeView.pivotY - py) > 0.01f) chargeView.pivotY = py
            }
            val tx = transform.chargeOffsetXDp * d
            val ty = transform.chargeOffsetYDp * d
            if (abs(chargeView.translationX - tx) > 0.01f) chargeView.translationX = tx
            if (abs(chargeView.translationY - ty) > 0.01f) chargeView.translationY = ty
            if (abs(chargeView.scaleX - transform.chargeScale) > 0.0005f) chargeView.scaleX = transform.chargeScale
            if (abs(chargeView.scaleY - transform.chargeScale) > 0.0005f) chargeView.scaleY = transform.chargeScale
            if (abs(chargeView.rotation - transform.chargeRotationDeg) > 0.01f) chargeView.rotation = transform.chargeRotationDeg
            if (transform.chargeColor != 0 && chargeView.getTag(TAG_LAST_YAS_CHARGE_COLOR) != transform.chargeColor) {
                chargeView.setTag(TAG_LAST_YAS_CHARGE_COLOR, transform.chargeColor)
                tintTextChildren(chargeView, transform.chargeColor)
            } else if (transform.chargeColor == 0 && chargeView.getTag(TAG_LAST_YAS_CHARGE_COLOR) != null) {
                chargeView.setTag(TAG_LAST_YAS_CHARGE_COLOR, null)
            }
            applyHiddenState(chargeView, "charging" in transform.hiddenLayers)
        }

        /** Java-friendly convenience hook for KeyguardIndicationController. */
        @JvmStatic
        fun applyLiveChargingTransform(chargeView: View?) {
            applyChargingTransform(chargeView, liveTransform.value)
        }

        @JvmStatic
        fun applyShortcutsTransform(root: ViewGroup, transform: ClockTransform) {
            val d = root.resources.displayMetrics.density
            val ty = transform.shortcutOffsetYDp * d
            val hidden = "shortcuts" in transform.hiddenLayers
            val startBtn = root.findViewById<View>(R.id.start_button)
            val endBtn = root.findViewById<View>(R.id.end_button)
            for (btn in arrayOf(startBtn, endBtn)) {
                if (btn == null) continue
                if (btn.width > 0 && btn.height > 0) {
                    val px = btn.width * 0.5f
                    val py = btn.height * 0.5f
                    if (abs(btn.pivotX - px) > 0.01f) btn.pivotX = px
                    if (abs(btn.pivotY - py) > 0.01f) btn.pivotY = py
                }
                if (abs(btn.scaleX - transform.shortcutScale) > 0.0005f) btn.scaleX = transform.shortcutScale
                if (abs(btn.scaleY - transform.shortcutScale) > 0.0005f) btn.scaleY = transform.shortcutScale
                if (abs(btn.translationY - ty) > 0.01f) btn.translationY = ty
                applyHiddenState(btn, hidden)
            }
        }

        @JvmStatic
        fun applyUdfpsTransform(udfpsView: View?, transform: ClockTransform) {
            if (udfpsView == null) return
            // Always keep pivot strictly centered on the optical sensor hardware coordinates.
            if (udfpsView.width > 0 && udfpsView.height > 0) {
                val px = udfpsView.width * 0.5f
                val py = udfpsView.height * 0.5f
                if (abs(udfpsView.pivotX - px) > 0.01f) udfpsView.pivotX = px
                if (abs(udfpsView.pivotY - py) > 0.01f) udfpsView.pivotY = py
            }
            if (abs(udfpsView.scaleX - transform.udfpsScale) > 0.0005f) udfpsView.scaleX = transform.udfpsScale
            if (abs(udfpsView.scaleY - transform.udfpsScale) > 0.0005f) udfpsView.scaleY = transform.udfpsScale
            if (udfpsView is com.android.systemui.keyguard.ui.view.DeviceEntryIconView) {
                udfpsView.yasUdfpsOverlay.customColorOverride = transform.udfpsColor
                val wantTint =
                    if (transform.udfpsColor != 0 && !com.android.systemui.yasvara.effects.YasSystemEffectsPolicy.currentUdfps.replacesStockGlyph) {
                        transform.udfpsColor
                    } else {
                        0
                    }
                val prevTint = (udfpsView.getTag(TAG_LAST_YAS_UDFPS_COLOR) as? Int) ?: 0
                if (prevTint != wantTint) {
                    udfpsView.setTag(TAG_LAST_YAS_UDFPS_COLOR, wantTint)
                    if (wantTint != 0) {
                        udfpsView.iconView.setColorFilter(wantTint)
                    } else {
                        udfpsView.iconView.clearColorFilter()
                    }
                }
            }
            applyHiddenState(udfpsView, "udfps" in transform.hiddenLayers)
        }

        @JvmStatic
        @JvmOverloads
        fun applyNotifTransform(
            notifView: View?,
            transform: ClockTransform,
            keyguardVisible: Boolean = true,
        ) {
            if (notifView == null) return
            if (!keyguardVisible) {
                if (notifView.translationX != 0f) notifView.translationX = 0f
                if (notifView.translationY != 0f) notifView.translationY = 0f
                if (notifView.scaleX != 1f) notifView.scaleX = 1f
                if (notifView.scaleY != 1f) notifView.scaleY = 1f
                if (notifView.rotation != 0f) notifView.rotation = 0f
                applyHiddenState(notifView, false)
                return
            }
            val d = notifView.resources.displayMetrics.density
            if (notifView.width > 0 && notifView.height > 0) {
                val px = notifView.width * 0.5f
                val py = notifView.height * 0.5f
                if (abs(notifView.pivotX - px) > 0.01f) notifView.pivotX = px
                if (abs(notifView.pivotY - py) > 0.01f) notifView.pivotY = py
            }
            val tx = transform.notifOffsetXDp * d
            val ty = transform.notifOffsetYDp * d
            if (abs(notifView.translationX - tx) > 0.01f) notifView.translationX = tx
            if (abs(notifView.translationY - ty) > 0.01f) notifView.translationY = ty
            if (abs(notifView.scaleX - transform.notifScale) > 0.0005f) notifView.scaleX = transform.notifScale
            if (abs(notifView.scaleY - transform.notifScale) > 0.0005f) notifView.scaleY = transform.notifScale
            if (abs(notifView.rotation - transform.notifRotationDeg) > 0.01f) notifView.rotation = transform.notifRotationDeg
            applyHiddenState(notifView, "notifications" in transform.hiddenLayers)
        }

        /** Applies independent Studio AOD notification app icon row transform while preserving burn-in offsets. */
        @JvmStatic
        @JvmOverloads
        fun applyAodNotifTransform(
            aodNotifView: View?,
            transform: ClockTransform,
            baseTxPx: Float = 0f,
            baseTyPx: Float = 0f,
        ) {
            if (aodNotifView == null) return
            val d = aodNotifView.resources.displayMetrics.density
            if (aodNotifView.width > 0 && aodNotifView.height > 0) {
                val px = aodNotifView.width * 0.5f
                val py = aodNotifView.height * 0.5f
                if (abs(aodNotifView.pivotX - px) > 0.01f) aodNotifView.pivotX = px
                if (abs(aodNotifView.pivotY - py) > 0.01f) aodNotifView.pivotY = py
            }
            val tx = baseTxPx + transform.aodNotifOffsetXDp * d
            val ty = baseTyPx + transform.aodNotifOffsetYDp * d
            if (abs(aodNotifView.translationX - tx) > 0.01f) aodNotifView.translationX = tx
            if (abs(aodNotifView.translationY - ty) > 0.01f) aodNotifView.translationY = ty
            if (abs(aodNotifView.scaleX - transform.aodNotifScale) > 0.0005f) aodNotifView.scaleX = transform.aodNotifScale
            if (abs(aodNotifView.scaleY - transform.aodNotifScale) > 0.0005f) aodNotifView.scaleY = transform.aodNotifScale
            if (abs(aodNotifView.rotation - transform.aodNotifRotationDeg) > 0.01f) aodNotifView.rotation = transform.aodNotifRotationDeg
        }

        private val stickerBitmapCache =
            object : LruCache<String, Bitmap>(4 * 1024) {
                override fun sizeOf(key: String, value: Bitmap): Int =
                    (value.allocationByteCount / 1024).coerceAtLeast(1)
            }

        @JvmStatic
        fun trimStickerCache() {
            stickerBitmapCache.evictAll()
        }

        private val stickerLoader =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "YasStickerDecode").apply { isDaemon = true }
            }

        private const val TAG_STICKER_URI = 0x7F590003
        private const val TAG_STICKER_CORNER = 0x7F590004

        /**
         * Synchronizes all user-uploaded photo/PNG stickers inside [root] (`KeyguardRootView` on
         * both the real lockscreen/AOD and `KeyguardPreviewRenderer`). Each sticker becomes a
         * native child view tagged `"yas_sticker:<id>"` so it participates in Photoshop Z-order!
         */
        @JvmStatic
        @JvmOverloads
        fun syncStickers(
            root: ViewGroup,
            transform: ClockTransform,
            dozeAmount: Float = 0f,
            onBoundsReady: (() -> Unit)? = null,
        ) {
            val desiredTags = transform.stickers.map { it.viewTag }.toSet()
            // Remove deleted sticker views
            for (i in root.childCount - 1 downTo 0) {
                val child = root.getChildAt(i)
                val tag = child.tag as? String ?: continue
                if (tag.startsWith("yas_sticker:") && tag !in desiredTags) {
                    root.removeViewAt(i)
                }
            }
            if (transform.stickers.isEmpty()) return

            val d = root.resources.displayMetrics.density
            val doze = dozeAmount.coerceIn(0f, 1f)
            var addedOrResized = false

            for (s in transform.stickers) {
                var iv = root.findViewWithTag<ImageView>(s.viewTag)
                val layoutPx = (s.sizeDp * d).toInt().coerceAtLeast(1)
                if (iv == null) {
                    iv = ImageView(root.context).apply {
                        id = View.generateViewId()
                        tag = s.viewTag
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        adjustViewBounds = true
                        isClickable = false
                        isFocusable = false
                    }
                    val lp =
                        if (root is ConstraintLayout) {
                            ConstraintLayout.LayoutParams(layoutPx, layoutPx).apply {
                                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                            }
                        } else {
                            ViewGroup.LayoutParams(layoutPx, layoutPx)
                        }
                    root.addView(iv, lp)
                    addedOrResized = true
                } else {
                    val lp = iv.layoutParams
                    if (lp != null && (lp.width != layoutPx || lp.height != layoutPx)) {
                        lp.width = layoutPx
                        lp.height = layoutPx
                        iv.layoutParams = lp
                        addedOrResized = true
                    }
                }

                // Rounded / circle clipping when user picks Rounded or Circle sticker shape
                val prevCorner = iv.getTag(TAG_STICKER_CORNER) as? Float
                if (prevCorner != s.cornerDp) {
                    iv.setTag(TAG_STICKER_CORNER, s.cornerDp)
                    if (s.cornerDp > 0.5f) {
                        val radiusPx = s.cornerDp * d
                        val isCircle = s.cornerDp >= 500f
                        iv.scaleType = ImageView.ScaleType.CENTER_CROP
                        iv.clipToOutline = true
                        iv.outlineProvider =
                            object : ViewOutlineProvider() {
                                override fun getOutline(view: View, outline: Outline) {
                                    val r =
                                        if (isCircle) min(view.width, view.height) * 0.5f
                                        else min(radiusPx, min(view.width, view.height) * 0.5f)
                                    outline.setRoundRect(0, 0, view.width, view.height, r)
                                }
                            }
                    } else {
                        iv.scaleType = ImageView.ScaleType.FIT_CENTER
                        iv.clipToOutline = false
                        iv.outlineProvider = ViewOutlineProvider.BACKGROUND
                    }
                }

                // Async bitmap load via ContentResolver (`content://org.yasvara.laras.media/stickers/...`)
                val normalizedUri = DepthSubjectView.normalizeStudioMediaUri(s.uri)
                val effScale = maxOf(1f, abs(s.scaleX), abs(s.scaleY))
                val targetPx = (s.sizeDp * d * effScale).toInt().coerceIn(1, 1024)
                val cacheKey = "$normalizedUri@$targetPx"
                val boundKey = iv.getTag(TAG_STICKER_URI) as? String
                if (boundKey != cacheKey) {
                    iv.setTag(TAG_STICKER_URI, cacheKey)
                    val cached = stickerBitmapCache.get(cacheKey)
                    if (cached != null && !cached.isRecycled) {
                        iv.setImageBitmap(cached)
                    } else {
                        val targetView = iv
                        val uriStr = normalizedUri
                        val keyStr = cacheKey
                        val maxDim = targetPx
                        val appCtx = root.context.applicationContext
                        stickerLoader.execute {
                            val bmp =
                                runCatching {
                                    val parsedUri = Uri.parse(uriStr)
                                    val bounds =
                                        BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                    appCtx.contentResolver.openInputStream(parsedUri)?.use {
                                        BitmapFactory.decodeStream(it, null, bounds)
                                    }
                                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                                        return@runCatching null
                                    }
                                    var sample = 1
                                    while (
                                        (bounds.outWidth / (sample * 2)) >= maxDim &&
                                            (bounds.outHeight / (sample * 2)) >= maxDim
                                    ) {
                                        sample *= 2
                                    }
                                    val decodeOpts =
                                        BitmapFactory.Options().apply { inSampleSize = sample }
                                    val decoded =
                                        appCtx.contentResolver.openInputStream(parsedUri)?.use {
                                            BitmapFactory.decodeStream(it, null, decodeOpts)
                                        } ?: return@runCatching null
                                    if (decoded.width > maxDim || decoded.height > maxDim) {
                                        val scale =
                                            min(
                                                maxDim.toFloat() / decoded.width,
                                                maxDim.toFloat() / decoded.height,
                                            )
                                        val outW = (decoded.width * scale).toInt().coerceAtLeast(1)
                                        val outH = (decoded.height * scale).toInt().coerceAtLeast(1)
                                        val scaled = Bitmap.createScaledBitmap(decoded, outW, outH, true)
                                        if (scaled !== decoded) decoded.recycle()
                                        scaled
                                    } else {
                                        decoded
                                    }
                                }.getOrNull()
                            if (bmp != null) {
                                stickerBitmapCache.put(keyStr, bmp)
                                targetView.post {
                                    if (targetView.getTag(TAG_STICKER_URI) == keyStr) {
                                        targetView.setImageBitmap(bmp)
                                        onBoundsReady?.invoke()
                                    }
                                }
                            } else {
                                targetView.post {
                                    if (targetView.getTag(TAG_STICKER_URI) == keyStr) {
                                        targetView.setTag(TAG_STICKER_URI, null)
                                    }
                                }
                            }
                        }
                    }
                }

                if (iv.width > 0 && iv.height > 0) {
                    val px = iv.width * 0.5f
                    val py = iv.height * 0.5f
                    if (abs(iv.pivotX - px) > 0.01f) iv.pivotX = px
                    if (abs(iv.pivotY - py) > 0.01f) iv.pivotY = py
                }
                val stx = s.offsetXDp * d
                val sty = s.offsetYDp * d
                if (abs(iv.translationX - stx) > 0.01f) iv.translationX = stx
                if (abs(iv.translationY - sty) > 0.01f) iv.translationY = sty
                if (abs(iv.scaleX - s.scaleX) > 0.0005f) iv.scaleX = s.scaleX
                if (abs(iv.scaleY - s.scaleY) > 0.0005f) iv.scaleY = s.scaleY
                if (abs(iv.rotation - s.rotationDeg) > 0.01f) iv.rotation = s.rotationDeg

                // Smooth cross-fade between Lock Screen and AOD according to per-sticker flags!
                val lockVis = if (s.showInLock) 1f else 0f
                val aodVis = if (s.showInAod) 1f else 0f
                val modeAlpha = lockVis * (1f - doze) + aodVis * doze
                val hidden = s.layerId in transform.hiddenLayers
                val wantAlpha = if (hidden) 0f else (s.opacity * modeAlpha).coerceIn(0f, 1f)
                val wantVis = if (hidden || modeAlpha <= 0.01f) View.INVISIBLE else View.VISIBLE
                if (abs(iv.alpha - wantAlpha) > 0.001f) iv.alpha = wantAlpha
                if (iv.visibility != wantVis) iv.visibility = wantVis
            }
            if (addedOrResized && root is KeyguardRootView) {
                root.invalidateDrawingOrder()
            }
        }

        @JvmStatic
        fun applyLayerOrder(root: KeyguardRootView, transform: ClockTransform) {
            root.yasLayerOrder = transform.layerOrder
            root.findViewById<View>(DepthSubjectView.VIEW_ID)?.let { depthView ->
                applyHiddenState(depthView, "depthSubject" in transform.hiddenLayers)
            }
        }
    }
}
