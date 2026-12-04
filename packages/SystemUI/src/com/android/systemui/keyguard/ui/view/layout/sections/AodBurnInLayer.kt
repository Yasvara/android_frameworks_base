/*
 * Copyright (C) 2023 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.keyguard.ui.view.layout.sections

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver.OnPreDrawListener
import androidx.constraintlayout.helper.widget.Layer
import com.android.systemui.keyguard.ui.view.KeyguardRootView
import com.android.systemui.plugins.keyguard.ui.clocks.ClockViewIds
import com.android.systemui.res.R
import com.android.systemui.yasvara.ClockTransform
import com.android.systemui.yasvara.LockLayout

class AodBurnInLayer(
    context: Context,
) : Layer(context) {
    // For setScale in Layer class, it stores it in mScaleX/Y and directly apply scale to
    // referenceViews instead of keeping the value in fields of View class
    // when we try to clone ConstraintSet, it will call getScaleX from View class and return 1.0
    // and when we clone and apply, it will reset everything in the layer
    // which cause the flicker from AOD to LS
    private var _scaleX = 1F
    private var _scaleY = 1F

    // As described for _scaleX and _scaleY, we have similar issue with translation
    private var _translationX = 0F
    private var _translationY = 0F
    private var wasNonIdentity = false
    private var lastAppliedSuperSx = Float.NaN
    private var lastAppliedSuperSy = Float.NaN
    private var lastAppliedSuperTx = Float.NaN
    private var lastAppliedSuperTy = Float.NaN
    private var lastAppliedRawT: ClockTransform? = null
    private var lastAppliedDoze = Float.NaN
    private var lastAppliedAodCfg: com.android.systemui.yasvara.effects.YasAodConfig? = null
    private var lastAppliedKeyguardShowing: Boolean? = null

    private val _predrawListener = OnPreDrawListener {
        val rawT = LockLayout.liveTransform.value
        if (rawT.isIdentity()) {
            // Only invoke Layer.transform() when scale/translation actually changed or restoring identity.
            // Unconditionally calling super.setScaleX/Y/TranslationX/Y every PreDraw triggers
            // invalidateViewProperty() when child transforms differ, causing a 120 FPS AOD loop!
            if (
                wasNonIdentity ||
                    lastAppliedSuperSx != _scaleX ||
                    lastAppliedSuperSy != _scaleY ||
                    lastAppliedSuperTx != _translationX ||
                    lastAppliedSuperTy != _translationY
            ) {
                super.setScaleX(_scaleX)
                super.setScaleY(_scaleY)
                super.setTranslationX(_translationX)
                super.setTranslationY(_translationY)
                lastAppliedSuperSx = _scaleX
                lastAppliedSuperSy = _scaleY
                lastAppliedSuperTx = _translationX
                lastAppliedSuperTy = _translationY
            }
            if (wasNonIdentity) {
                applyYasLockTransform()
            }
        } else {
            // NEVER call Layer.transform() before applyYasLockTransform() when custom transforms
            // are active: flipping children 2.6x -> 1.0x -> 2.6x on every PreDraw forces a
            // perpetual 120 FPS redraw loop on AOD, pinning DSI wakelock & bloating native heap!
            applyYasLockTransformIfNeeded()
        }
        true
    }

    /**
     * Fast zero-allocation pre-draw guard: skips work completely when neither the transform/doze
     * state nor any child view's actual matrix drifted (e.g. from a layout/ConstraintSet pass).
     */
    private fun applyYasLockTransformIfNeeded() {
        val rawT = LockLayout.liveTransform.value
        val doze = LockLayout.liveDozeAmount.value
        val aodCfg = com.android.systemui.yasvara.effects.YasSystemEffectsPolicy.currentAod
        val host = parent as? ViewGroup ?: return
        val keyguardShowing = host.visibility == View.VISIBLE && host.alpha > 0.01f
        val stateSame =
            wasNonIdentity &&
                lastAppliedRawT === rawT &&
                lastAppliedDoze == doze &&
                lastAppliedAodCfg === aodCfg &&
                lastAppliedKeyguardShowing == keyguardShowing &&
                lastAppliedSuperSx == _scaleX &&
                lastAppliedSuperSy == _scaleY &&
                lastAppliedSuperTx == _translationX &&
                lastAppliedSuperTy == _translationY
        if (stateSame && !anyChildDrifted(host, rawT.interpolatedForDoze(doze))) {
            return
        }
        lastAppliedRawT = rawT
        lastAppliedDoze = doze
        lastAppliedAodCfg = aodCfg
        lastAppliedKeyguardShowing = keyguardShowing
        lastAppliedSuperSx = _scaleX
        lastAppliedSuperSy = _scaleY
        lastAppliedSuperTx = _translationX
        lastAppliedSuperTy = _translationY
        applyYasLockTransform()
    }

    private fun anyChildDrifted(host: ViewGroup, t: ClockTransform): Boolean {
        val d = resources.displayMetrics.density
        val txPx = ClockTransform.clockTxPx(t, d)
        val dynamic = t.resizeMode == "dynamic"
        host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE)?.let { v ->
            val wantSx =
                if (dynamic && v is org.yasvara.clocks.ClockFaceView) _scaleX * v.dynamicOverflowScaleX
                else _scaleX * t.scaleX
            val wantSy =
                if (dynamic && v is org.yasvara.clocks.ClockFaceView) _scaleY * v.dynamicOverflowScaleY
                else _scaleY * t.scaleY
            if (
                kotlin.math.abs(v.translationX - txPx) > 0.5f ||
                    kotlin.math.abs(v.rotation - t.rotationDeg) > 0.1f ||
                    kotlin.math.abs(v.scaleX - wantSx) > 0.005f ||
                    kotlin.math.abs(v.scaleY - wantSy) > 0.005f
            ) {
                return true
            }
        }
        host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL)?.let { v ->
            val wantTx = _translationX + txPx
            val wantTy = _translationY + ClockTransform.smallClockTyPx(t, d)
            if (kotlin.math.abs(v.translationX - wantTx) > 0.5f || kotlin.math.abs(v.translationY - wantTy) > 0.5f) {
                return true
            }
        }
        host.findViewById<View>(R.id.keyguard_slice_view)?.let { dv ->
            val wantTx = _translationX + t.dateOffsetXDp * d
            val wantTy = _translationY + t.dateOffsetYDp * d
            if (
                kotlin.math.abs(dv.translationX - wantTx) > 0.5f ||
                    kotlin.math.abs(dv.translationY - wantTy) > 0.5f ||
                    kotlin.math.abs(dv.scaleX - t.dateScale) > 0.005f
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Re-applies Yasvara Studio's continuous lock-screen per-element transforms & layer order
     * idempotently when state changes or a layout pass resets referenced views.
     */
    private fun applyYasLockTransform() {
        val rawT = LockLayout.liveTransform.value
        val t = LockLayout.effectiveLiveTransform
        val host = parent as? ViewGroup ?: return
        val d = resources.displayMetrics.density
        if (rawT.isIdentity()) {
            if (!wasNonIdentity) return
            wasNonIdentity = false
            lastAppliedRawT = rawT
            host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL)?.let { v ->
                if (v.rotation != 0f) v.rotation = 0f
                ClockTransform.clearEffectIfNeeded(v)
                if (v is org.yasvara.clocks.ClockFaceView) v.setDynamicTransform(1f, 1f, false, "solid")
            }
            host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE)?.let { v ->
                if (v.rotation != 0f) v.rotation = 0f
                val targetTy = ClockTransform.computeLargeClockTyPreservingBase(v, t, d)
                if (kotlin.math.abs(v.translationY - targetTy) > 0.01f) v.translationY = targetTy
                ClockTransform.clearEffectIfNeeded(v)
                if (v is org.yasvara.clocks.ClockFaceView) v.setDynamicTransform(1f, 1f, false, "solid")
            }
            LockLayout.applyDateTransform(host, t, baseTxPx = _translationX, baseTyPx = _translationY)
            LockLayout.applyChargingTransform(host.findViewById(R.id.keyguard_indication_area), t)
            LockLayout.applyShortcutsTransform(host, t)
            LockLayout.applyUdfpsTransform(host.findViewById(R.id.device_entry_icon_view), t)
            LockLayout.applyAodNotifTransform(
                host.findViewById(R.id.aod_notification_icon_container),
                t,
                baseTxPx = _translationX,
                baseTyPx = _translationY,
            )
            LockLayout.applyNotifTransform(
                host.rootView?.findViewById(R.id.shared_notification_container),
                t,
                keyguardVisible = false,
            )
            if (host is KeyguardRootView) {
                LockLayout.applyLayerOrder(host, t)
            }
            return
        }
        wasNonIdentity = true
        val txPx = ClockTransform.clockTxPx(t, d)
        val smallTyPx = ClockTransform.smallClockTyPx(t, d)
        host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL)?.let { v ->
            ClockTransform.applyClockVisuals(
                v = v,
                t = t,
                baseScaleX = _scaleX,
                baseScaleY = _scaleY,
                txPx = _translationX + txPx,
                tyPx = _translationY + smallTyPx,
                applyAlpha = false,
            )
        }
        host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE)?.let { v ->
            ClockTransform.applyClockVisuals(
                v = v,
                t = t,
                baseScaleX = _scaleX,
                baseScaleY = _scaleY,
                txPx = txPx,
                tyPx = ClockTransform.computeLargeClockTyPreservingBase(v, t, d),
                applyAlpha = false,
            )
        }
        LockLayout.applyDateTransform(host, t, baseTxPx = _translationX, baseTyPx = _translationY)
        LockLayout.applyChargingTransform(host.findViewById(R.id.keyguard_indication_area), t)
        LockLayout.applyShortcutsTransform(host, t)
        LockLayout.applyUdfpsTransform(host.findViewById(R.id.device_entry_icon_view), t)
        LockLayout.applyAodNotifTransform(
            host.findViewById(R.id.aod_notification_icon_container),
            t,
            baseTxPx = _translationX,
            baseTyPx = _translationY,
        )
        val keyguardShowing = host.visibility == View.VISIBLE && host.alpha > 0.01f
        LockLayout.applyNotifTransform(
            host.rootView?.findViewById(R.id.shared_notification_container),
            t,
            keyguardVisible = keyguardShowing,
        )
        if (host is KeyguardRootView) {
            LockLayout.applyLayerOrder(host, t)
        }
    }

    // avoid adding views with same ids
    override fun addView(view: View?) {
        view?.let { if (it.id !in referencedIds) super.addView(view) }
    }

    fun registerListener(rootView: View) {
        rootView.viewTreeObserver.addOnPreDrawListener(_predrawListener)
    }

    fun unregisterListener(rootView: View) {
        rootView.viewTreeObserver.removeOnPreDrawListener(_predrawListener)
    }

    override fun setScaleX(scaleX: Float) {
        if (kotlin.math.abs(_scaleX - scaleX) < 0.0001f) return
        _scaleX = scaleX
        if (LockLayout.liveTransform.value.isIdentity()) {
            super.setScaleX(scaleX)
        } else {
            applyYasLockTransformIfNeeded()
        }
    }

    override fun getScaleX(): Float {
        return _scaleX
    }

    override fun setScaleY(scaleY: Float) {
        if (kotlin.math.abs(_scaleY - scaleY) < 0.0001f) return
        _scaleY = scaleY
        if (LockLayout.liveTransform.value.isIdentity()) {
            super.setScaleY(scaleY)
        } else {
            applyYasLockTransformIfNeeded()
        }
    }

    override fun getScaleY(): Float {
        return _scaleY
    }

    override fun setTranslationX(dx: Float) {
        if (kotlin.math.abs(_translationX - dx) < 0.01f) return
        _translationX = dx
        if (LockLayout.liveTransform.value.isIdentity()) {
            super.setTranslationX(dx)
        } else {
            applyYasLockTransformIfNeeded()
        }
    }

    override fun getTranslationX(): Float {
        return _translationX
    }

    override fun setTranslationY(dy: Float) {
        if (kotlin.math.abs(_translationY - dy) < 0.01f) return
        _translationY = dy
        if (LockLayout.liveTransform.value.isIdentity()) {
            super.setTranslationY(dy)
        } else {
            applyYasLockTransformIfNeeded()
        }
    }

    override fun getTranslationY(): Float {
        return _translationY
    }
}
