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
import com.android.systemui.plugins.keyguard.ui.clocks.ClockViewIds
import com.android.systemui.res.R
import com.android.systemui.shared.R as sharedR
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

    private val _predrawListener = OnPreDrawListener {
        super.setScaleX(_scaleX)
        super.setScaleY(_scaleY)
        super.setTranslationX(_translationX)
        super.setTranslationY(_translationY)
        applyYasLockTransform()
        true
    }

    /**
     * Re-applies Yasvara Studio's continuous lock-screen clock/date/notification transform right
     * after `Layer.transform()` finishes each pre-draw pass so `AodBurnInLayer` never wipes
     * `scaleX`/`scaleY`/`translationX`/`translationY` on `LOCKSCREEN_CLOCK_VIEW_SMALL` or
     * `keyguard_slice_view`. Zero allocations per frame.
     */
    private fun applyYasLockTransform() {
        val t = LockLayout.liveTransform.value
        val host = parent as? ViewGroup ?: return
        val d = resources.displayMetrics.density
        if (t.isIdentity()) {
            host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL)?.let { v ->
                if (v.rotation != 0f) v.rotation = 0f
                v.setRenderEffect(null)
                if (v is org.yasvara.clocks.ClockFaceView) v.setDynamicTransform(1f, 1f, false, "solid")
            }
            host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE)?.let { v ->
                if (v.rotation != 0f) v.rotation = 0f
                v.setRenderEffect(null)
                if (v is org.yasvara.clocks.ClockFaceView) v.setDynamicTransform(1f, 1f, false, "solid")
            }
            host.rootView
                ?.findViewById<View>(R.id.shared_notification_container)
                ?.let { if (it.translationY != 0f) it.translationY = 0f }
            return
        }
        val txPx = t.offsetXDp * d
        val smallTyPx = if (t.biasY in 0f..1f) ((t.biasY - 0.18f) * 260f * d) else 0f
        host.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL)?.let { v ->
            com.android.systemui.yasvara.ClockTransform.applyClockVisuals(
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
            com.android.systemui.yasvara.ClockTransform.applyClockVisuals(
                v = v,
                t = t,
                baseScaleX = _scaleX,
                baseScaleY = _scaleY,
                txPx = txPx,
                tyPx = v.translationY,
                applyAlpha = false,
            )
        }
        val dateTx = _translationX + t.dateOffsetXDp * d
        val dateTy = _translationY + t.dateOffsetYDp * d + smallTyPx
        host.findViewById<View>(R.id.keyguard_slice_view)?.let { dv ->
            dv.translationX = dateTx
            dv.translationY = dateTy
        }
        host.findViewById<View>(sharedR.id.date_smartspace_view)?.let { dv ->
            dv.translationX = dateTx
            dv.translationY = dateTy
        }
        host.findViewById<View>(sharedR.id.bc_smartspace_view)?.let { dv ->
            dv.translationX = dateTx
            dv.translationY = dateTy
        }
        host.findViewById<View>(sharedR.id.date_smartspace_view_large)?.let { dv ->
            dv.translationX = dateTx
            dv.translationY = dateTy
        }
        host.findViewById<View>(sharedR.id.weather_smartspace_view_large)?.let { dv ->
            dv.translationX = dateTx
            dv.translationY = dateTy
        }
        val keyguardShowing = host.visibility == View.VISIBLE && host.alpha > 0.01f
        val notifShiftPx = if (keyguardShowing) (t.notifOffsetYDp * d + smallTyPx) else 0f
        host.rootView
            ?.findViewById<View>(R.id.shared_notification_container)
            ?.translationY = notifShiftPx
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
