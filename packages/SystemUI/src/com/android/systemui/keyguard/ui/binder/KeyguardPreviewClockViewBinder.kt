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
 *
 */

package com.android.systemui.keyguard.ui.binder

import android.content.res.Resources
import android.view.View
import android.view.View.INVISIBLE
import android.view.View.VISIBLE
import android.view.ViewGroup
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.app.tracing.coroutines.launchTraced as launch
import com.android.systemui.customization.clocks.utils.ViewUtils.animateToAlpha
import com.android.systemui.keyguard.shared.model.ClockSizeSetting
import com.android.systemui.keyguard.ui.viewmodel.KeyguardPreviewClockViewModel
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.keyguard.ui.clocks.ClockController
import com.android.systemui.plugins.keyguard.ui.clocks.ClockFaceController.Companion.updateTheme
import com.android.systemui.plugins.keyguard.ui.clocks.ClockPreviewConfig
import com.android.systemui.plugins.keyguard.ui.clocks.ClockViewIds
import com.android.systemui.shared.clocks.ClockRegistry
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.DIM_ALPHA
import com.android.systemui.yasvara.ClockTransform
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

/** Binder for the small clock view, large clock view. */
object KeyguardPreviewClockViewBinder {
    val lockViewId = View.generateViewId()

    @JvmStatic
    fun bind(
        largeClockHostView: View,
        smallClockHostView: View,
        viewModel: KeyguardPreviewClockViewModel,
    ) {
        largeClockHostView.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch("$TAG#viewModel.isLargeClockVisible") {
                    viewModel.isLargeClockVisible.collect { largeClockHostView.isVisible = it }
                }
            }
        }

        smallClockHostView.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch("$TAG#viewModel.isSmallClockVisible") {
                    viewModel.isSmallClockVisible.collect { smallClockHostView.isVisible = it }
                }
            }
        }
    }

    @JvmStatic
    fun bind(
        rootView: ConstraintLayout,
        viewModel: KeyguardPreviewClockViewModel,
        clockRegistry: ClockRegistry,
        updateClockAppearance: suspend (ClockController, Resources) -> Unit,
        clockPreviewConfig: ClockPreviewConfig,
        largeClockBias: Flow<Float> = flowOf(0.5f),
        clockTransform: Flow<ClockTransform> = flowOf(ClockTransform.DEFAULT),
    ) {
        rootView.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var lastClock: ClockController? = null
                launch("$TAG#viewModel.previewClock") {
                        combine(
                                viewModel.previewClock,
                                viewModel.previewClockSize,
                                viewModel.showClock,
                                largeClockBias,
                                clockTransform,
                                ::PreviewClockState,
                            )
                            .collect { (currentClock, clockSize, showClock, bias, transform) ->
                                if (currentClock === lastClock) {
                                    // Only placement or stretch transform changed: update live at 120 Hz.
                                    applyPreviewConstraints(
                                        clockPreviewConfig, rootView, currentClock, clockSize,
                                        showClock, bias, transform,
                                    )
                                    return@collect
                                }
                                lastClock?.let { clock ->
                                    (clock.largeClock.layout.views + clock.smallClock.layout.views)
                                        .forEach { rootView.removeView(it) }
                                }
                                lastClock = currentClock
                                updateClockAppearance(currentClock, rootView.context.resources)

                                if (viewModel.shouldHighlightSelectedAffordance) {
                                    (currentClock.largeClock.layout.views +
                                            currentClock.smallClock.layout.views)
                                        .forEach { it.alpha = DIM_ALPHA }
                                }
                                currentClock.largeClock.layout.views.forEach {
                                    (it.parent as? ViewGroup)?.removeView(it)
                                    rootView.addView(it)
                                }

                                currentClock.smallClock.layout.views.forEach {
                                    (it.parent as? ViewGroup)?.removeView(it)
                                    rootView.addView(it)
                                }
                                applyPreviewConstraints(
                                    clockPreviewConfig,
                                    rootView,
                                    currentClock,
                                    clockSize,
                                    showClock,
                                    bias,
                                    transform,
                                )
                            }
                    }
                    .invokeOnCompletion {
                        // recover seed color especially for Transit clock
                        lastClock?.apply {
                            smallClock.updateTheme { it.copy(seedColor = clockRegistry.seedColor) }
                            largeClock.updateTheme { it.copy(seedColor = clockRegistry.seedColor) }
                        }
                        lastClock = null
                    }
            }
        }
    }

    // Track the current show clock flag. If it turns from false to true, animate fade-in.
    private var currentShowClock: Boolean? = null

    private fun applyPreviewConstraints(
        clockPreviewConfig: ClockPreviewConfig,
        rootView: ConstraintLayout,
        previewClock: ClockController,
        clockSize: ClockSizeSetting?,
        showClock: Boolean,
        largeClockBias: Float,
        transform: ClockTransform,
    ) {
        val shouldFadeIn = (currentShowClock == false) && showClock

        val cs = ConstraintSet().apply { clone(rootView) }
        val configWithUpdatedLockId =
            if (rootView.getViewById(lockViewId) != null) {
                clockPreviewConfig.copy(lockViewId = lockViewId)
            } else {
                clockPreviewConfig
            }
        previewClock.largeClock.layout.applyPreviewConstraints(configWithUpdatedLockId, cs)
        previewClock.smallClock.layout.applyPreviewConstraints(configWithUpdatedLockId, cs)
        val effectiveBias = if (transform.biasY in 0f..1f) transform.biasY else largeClockBias
        cs.setVerticalBias(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE, effectiveBias)
        cs.applyTo(rootView)

        val density = rootView.resources.displayMetrics.density
        val txPx = transform.offsetXDp * density
        val smallTyPx =
            if (transform.biasY in 0f..1f) ((transform.biasY - 0.18f) * 260f * density) else 0f
        previewClock.largeClock.layout.views.forEach { v ->
            ClockTransform.applyClockVisuals(
                v = v,
                t = transform,
                txPx = txPx,
                tyPx = 0f,
            )
        }
        previewClock.smallClock.layout.views.forEach { v ->
            ClockTransform.applyClockVisuals(
                v = v,
                t = transform,
                txPx = txPx,
                tyPx = smallTyPx,
            )
        }
        // Shift Smartspace / Date views (including keyguard_slice_view) live in preview!
        val dateTx = transform.dateOffsetXDp * density
        val dateTy = transform.dateOffsetYDp * density + smallTyPx
        listOf(
                com.android.systemui.res.R.id.keyguard_slice_view,
                com.android.systemui.shared.R.id.date_smartspace_view,
                com.android.systemui.shared.R.id.date_smartspace_view_large,
                com.android.systemui.shared.R.id.weather_smartspace_view_large,
                com.android.systemui.shared.R.id.bc_smartspace_view,
            )
            .forEach { id ->
                rootView.findViewById<View>(id)?.let { dv ->
                    dv.translationX = dateTx
                    dv.translationY = dateTy
                    ClockTransform.applyDateStyle(dv, transform.dateStyle)
                }
            }
        rootView.requestLayout()

        // When previewClockSize is the initial value, make both clocks invisible to avoid flicker
        val largeClockVisibility =
            if (showClock)
                when (clockSize) {
                    ClockSizeSetting.DYNAMIC,
                    ClockSizeSetting.LARGE -> VISIBLE
                    ClockSizeSetting.SMALL -> INVISIBLE
                    null -> INVISIBLE
                }
            else INVISIBLE
        val smallClockVisibility =
            if (showClock)
                when (clockSize) {
                    ClockSizeSetting.DYNAMIC,
                    ClockSizeSetting.LARGE -> INVISIBLE
                    ClockSizeSetting.SMALL -> VISIBLE
                    null -> INVISIBLE
                }
            else INVISIBLE
        setVisibility(previewClock.largeClock.layout.views, largeClockVisibility, shouldFadeIn)
        setVisibility(previewClock.smallClock.layout.views, smallClockVisibility, shouldFadeIn)
        if (shouldFadeIn) {
            if (largeClockVisibility == VISIBLE) {
                previewClock.largeClock.layout.views.forEach { it.animateToAlpha(1F) }
            }
            if (smallClockVisibility == VISIBLE) {
                previewClock.smallClock.layout.views.forEach { it.animateToAlpha(1F) }
            }
        }
        currentShowClock = showClock
    }

    private fun setVisibility(views: Iterable<View>, visibility: Int, shouldFadeIn: Boolean) {
        views.forEach { view ->
            if (shouldFadeIn && visibility == VISIBLE) {
                view.alpha = 0F
            }
            view.visibility = visibility
        }
    }

    private const val TAG = "KeyguardPreviewClockViewBinder"

    private data class PreviewClockState(
        val clock: ClockController,
        val size: ClockSizeSetting,
        val show: Boolean,
        val largeClockBias: Float,
        val transform: ClockTransform,
    )
}
