/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.lockscreen

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.android.keyguard.KeyguardSliceView
import com.android.systemui.keyguard.ui.view.DeviceEntryIconView
import com.android.systemui.keyguard.ui.view.KeyguardRootView
import com.android.systemui.res.R
import com.android.systemui.shared.R as sharedR
import com.android.systemui.yasvara.ClockTransform
import com.android.systemui.yasvara.DepthSubjectView
import com.android.systemui.yasvara.effects.YasSystemEffectsPolicy
import kotlin.math.abs

/**
 * Pure, allocation-free Lock Screen view transform applicator & unified rebase facade.
 *
 * Isolating all per-element view mutation here keeps `LockLayout` a thin `CoreStartable` and gives
 * upstream AOSP keyguard binders a single 1-line delegation point ([applyAllElements]) during
 * future AOSP QPR/major rebases.
 */
object LockViewApplier {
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

    private fun centerPivotIfMeasured(v: View) {
        if (v.width > 0 && v.height > 0) {
            val px = v.width * 0.5f
            val py = v.height * 0.5f
            if (abs(v.pivotX - px) > 0.01f) v.pivotX = px
            if (abs(v.pivotY - py) > 0.01f) v.pivotY = py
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

    private fun tintTextChildren(v: View, color: Int) {
        if (v is TextView) {
            if (v.currentTextColor != color) v.setTextColor(color)
        } else if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                tintTextChildren(v.getChildAt(i), color)
            }
        }
    }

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
        val savedAod = YasSystemEffectsPolicy.currentAod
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
            } else {
                centerPivotIfMeasured(dv)
            }
            if (abs(dv.translationX - tx) > 0.01f) dv.translationX = tx
            if (abs(dv.translationY - ty) > 0.01f) dv.translationY = ty
            if (abs(dv.scaleX - transform.dateScale) > 0.0005f) dv.scaleX = transform.dateScale
            if (abs(dv.scaleY - transform.dateScale) > 0.0005f) dv.scaleY = transform.dateScale
            if (abs(dv.rotation - transform.dateRotationDeg) > 0.01f) dv.rotation = transform.dateRotationDeg
            applyHiddenState(dv, hidden)
        }
    }

    fun applyChargingTransform(chargeView: View?, transform: ClockTransform) {
        if (chargeView == null) return
        val d = chargeView.resources.displayMetrics.density
        centerPivotIfMeasured(chargeView)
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

    fun applyShortcutsTransform(root: ViewGroup, transform: ClockTransform) {
        val d = root.resources.displayMetrics.density
        val ty = transform.shortcutOffsetYDp * d
        val hidden = "shortcuts" in transform.hiddenLayers
        val startBtn = root.findViewById<View>(R.id.start_button)
        val endBtn = root.findViewById<View>(R.id.end_button)
        for (btn in arrayOf(startBtn, endBtn)) {
            if (btn == null) continue
            centerPivotIfMeasured(btn)
            if (abs(btn.scaleX - transform.shortcutScale) > 0.0005f) btn.scaleX = transform.shortcutScale
            if (abs(btn.scaleY - transform.shortcutScale) > 0.0005f) btn.scaleY = transform.shortcutScale
            if (abs(btn.translationY - ty) > 0.01f) btn.translationY = ty
            applyHiddenState(btn, hidden)
        }
    }

    fun applyUdfpsTransform(udfpsView: View?, transform: ClockTransform) {
        if (udfpsView == null) return
        centerPivotIfMeasured(udfpsView)
        if (abs(udfpsView.scaleX - transform.udfpsScale) > 0.0005f) udfpsView.scaleX = transform.udfpsScale
        if (abs(udfpsView.scaleY - transform.udfpsScale) > 0.0005f) udfpsView.scaleY = transform.udfpsScale
        if (udfpsView is DeviceEntryIconView) {
            udfpsView.yasUdfpsOverlay.customColorOverride = transform.udfpsColor
            val wantTint =
                if (transform.udfpsColor != 0 && !YasSystemEffectsPolicy.currentUdfps.replacesStockGlyph) {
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
        centerPivotIfMeasured(notifView)
        val tx = transform.notifOffsetXDp * d
        val ty = transform.notifOffsetYDp * d
        if (abs(notifView.translationX - tx) > 0.01f) notifView.translationX = tx
        if (abs(notifView.translationY - ty) > 0.01f) notifView.translationY = ty
        if (abs(notifView.scaleX - transform.notifScale) > 0.0005f) notifView.scaleX = transform.notifScale
        if (abs(notifView.scaleY - transform.notifScale) > 0.0005f) notifView.scaleY = transform.notifScale
        if (abs(notifView.rotation - transform.notifRotationDeg) > 0.01f) notifView.rotation = transform.notifRotationDeg
        applyHiddenState(notifView, "notifications" in transform.hiddenLayers)
    }

    fun applyAodNotifTransform(
        aodNotifView: View?,
        transform: ClockTransform,
        baseTxPx: Float = 0f,
        baseTyPx: Float = 0f,
    ) {
        if (aodNotifView == null) return
        val d = aodNotifView.resources.displayMetrics.density
        centerPivotIfMeasured(aodNotifView)
        val tx = baseTxPx + transform.aodNotifOffsetXDp * d
        val ty = baseTyPx + transform.aodNotifOffsetYDp * d
        if (abs(aodNotifView.translationX - tx) > 0.01f) aodNotifView.translationX = tx
        if (abs(aodNotifView.translationY - ty) > 0.01f) aodNotifView.translationY = ty
        if (abs(aodNotifView.scaleX - transform.aodNotifScale) > 0.0005f) aodNotifView.scaleX = transform.aodNotifScale
        if (abs(aodNotifView.scaleY - transform.aodNotifScale) > 0.0005f) aodNotifView.scaleY = transform.aodNotifScale
        if (abs(aodNotifView.rotation - transform.aodNotifRotationDeg) > 0.01f) aodNotifView.rotation = transform.aodNotifRotationDeg
    }

    fun applyLayerOrder(root: KeyguardRootView, transform: ClockTransform) {
        root.yasLayerOrder = transform.layerOrder
        root.findViewById<View>(DepthSubjectView.VIEW_ID)?.let { depthView ->
            applyHiddenState(depthView, "depthSubject" in transform.hiddenLayers)
        }
    }

    /**
     * Unified 1-call facade applying all non-clock lock-screen element transforms + stickers +
     * layer order on [root], minimizing upstream AOSP binder hook footprints across rebases.
     */
    fun applyAllElements(
        root: ViewGroup,
        transform: ClockTransform,
        dozeAmount: Float = 0f,
        keyguardVisible: Boolean = true,
        includeStickers: Boolean = true,
        onStickerBoundsReady: (() -> Unit)? = null,
    ) {
        applyDateTransform(root, transform)
        applyChargingTransform(root.findViewById(R.id.keyguard_indication_area), transform)
        applyShortcutsTransform(root, transform)
        applyUdfpsTransform(root.findViewById(R.id.device_entry_icon_view), transform)
        applyNotifTransform(root.findViewById(R.id.nssl_placeholder), transform, keyguardVisible)
        applyAodNotifTransform(root.findViewById(R.id.aod_notification_icon_container), transform)
        if (includeStickers) {
            LockStickerHost.syncStickers(root, transform, dozeAmount, onStickerBoundsReady)
        }
        if (root is KeyguardRootView) {
            applyLayerOrder(root, transform)
        }
    }
}
