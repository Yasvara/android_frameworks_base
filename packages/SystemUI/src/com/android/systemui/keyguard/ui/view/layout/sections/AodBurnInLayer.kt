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

    private val _predrawListener = OnPreDrawListener {
        super.setScaleX(_scaleX)
        super.setScaleY(_scaleY)
        super.setTranslationX(_translationX)
        super.setTranslationY(_translationY)
        applyYasLockTransform()
        true
    }

    /**
     * Re-applies Yasvara Studio's continuous lock-screen per-element transforms & layer order
     * right after `Layer.transform()` finishes each pre-draw pass so `AodBurnInLayer` never wipes
     * `scaleX`/`scaleY`/`translationX`/`translationY`/`rotation` on referenced views.
     */
    private fun applyYasLockTransform() {
        val rawT = LockLayout.liveTransform.value
        val t = LockLayout.effectiveLiveTransform
        val host = parent as? ViewGroup ?: return
        val d = resources.displayMetrics.density
        if (rawT.isIdentity()) {
            if (!wasNonIdentity) return
            wasNonIdentity = false
            host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL)?.let { v ->
                if (v.rotation != 0f) v.rotation = 0f
                v.setRenderEffect(null)
                if (v is org.yasvara.clocks.ClockFaceView) v.setDynamicTransform(1f, 1f, false, "solid")
            }
            host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE)?.let { v ->
                if (v.rotation != 0f) v.rotation = 0f
                v.translationY = ClockTransform.computeLargeClockTyPreservingBase(v, t, d)
                v.setRenderEffect(null)
                if (v is org.yasvara.clocks.ClockFaceView) v.setDynamicTransform(1f, 1f, false, "solid")
            }
            LockLayout.applyDateTransform(host, t, baseTxPx = _translationX, baseTyPx = _translationY)
            LockLayout.applyChargingTransform(host.findViewById(R.id.keyguard_indication_area), t)
            LockLayout.applyShortcutsTransform(host, t)
            LockLayout.applyUdfpsTransform(host.findViewById(R.id.device_entry_icon_view), t)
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
        _scaleX = scaleX
        super.setScaleX(scaleX)
    }

    override fun getScaleX(): Float {
        return _scaleX
    }

    override fun setScaleY(scaleY: Float) {
        _scaleY = scaleY
        super.setScaleY(scaleY)
    }

    override fun getScaleY(): Float {
        return _scaleY
    }

    override fun setTranslationX(dx: Float) {
        _translationX = dx
        super.setTranslationX(dx)
    }

    override fun getTranslationX(): Float {
        return _translationX
    }

    override fun setTranslationY(dy: Float) {
        _translationY = dy
        super.setTranslationY(dy)
    }

    override fun getTranslationY(): Float {
        return _translationY
    }
}
