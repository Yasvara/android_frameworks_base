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

package com.android.systemui.keyguard.ui.view.layout.sections

import android.content.Context
import android.view.View
import androidx.constraintlayout.widget.Barrier
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.constraintlayout.widget.ConstraintSet.BOTTOM
import androidx.constraintlayout.widget.ConstraintSet.END
import androidx.constraintlayout.widget.ConstraintSet.GONE
import androidx.constraintlayout.widget.ConstraintSet.PARENT_ID
import androidx.constraintlayout.widget.ConstraintSet.START
import androidx.constraintlayout.widget.ConstraintSet.TOP
import androidx.constraintlayout.widget.ConstraintSet.VISIBLE
import androidx.constraintlayout.widget.ConstraintSet.WRAP_CONTENT
import com.android.systemui.customization.clocks.R as clocksR
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.keyguard.domain.interactor.KeyguardBlueprintInteractor
import com.android.systemui.keyguard.domain.interactor.KeyguardClockInteractor
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.ui.binder.KeyguardClockViewBinder
import com.android.systemui.keyguard.ui.viewmodel.AodBurnInViewModel
import com.android.systemui.keyguard.ui.viewmodel.KeyguardClockViewModel
import com.android.systemui.keyguard.ui.viewmodel.KeyguardRootViewModel
import com.android.systemui.plugins.keyguard.ui.clocks.ClockController
import com.android.systemui.plugins.keyguard.ui.clocks.ClockFaceLayout
import com.android.systemui.plugins.keyguard.ui.clocks.ClockViewIds
import com.android.systemui.res.R
import com.android.systemui.shade.LargeScreenHeaderHelper
import com.android.systemui.shade.ShadeDisplayAware
import com.android.systemui.shared.R as sharedR
import com.android.systemui.util.ui.value
import com.android.systemui.yasvara.ClockTransform
import com.android.systemui.yasvara.LockLayout
import com.android.systemui.yasvara.LockLayout.Companion.largeClockBias
import dagger.Lazy
import javax.inject.Inject
import kotlinx.coroutines.DisposableHandle

internal fun ConstraintSet.setVisibility(views: Iterable<View>, visibility: Int) =
    views.forEach { view -> this.setVisibility(view.id, visibility) }

private fun ConstraintSet.setAlpha(views: Iterable<View>, alpha: Float) =
    views.forEach { view -> this.setAlpha(view.id, alpha) }

private fun ConstraintSet.setScaleX(views: Iterable<View>, scaleX: Float) =
    views.forEach { view -> this.setScaleX(view.id, scaleX) }

private fun ConstraintSet.setScaleY(views: Iterable<View>, scaleY: Float) =
    views.forEach { view -> this.setScaleY(view.id, scaleY) }

@SysUISingleton
class ClockSection
@Inject
constructor(
    private val clockInteractor: KeyguardClockInteractor,
    protected val keyguardClockViewModel: KeyguardClockViewModel,
    @ShadeDisplayAware private val context: Context,
    val blueprintInteractor: Lazy<KeyguardBlueprintInteractor>,
    private val rootViewModel: KeyguardRootViewModel,
    private val aodBurnInViewModel: AodBurnInViewModel,
    private val largeScreenHeaderHelperLazy: Lazy<LargeScreenHeaderHelper>,
    private val lockLayout: LockLayout,
) : KeyguardSection() {
    private var disposableHandle: DisposableHandle? = null

    override fun addViews(constraintLayout: ConstraintLayout) {}

    override fun bindData(constraintLayout: ConstraintLayout) {
        disposableHandle?.dispose()
        disposableHandle =
            KeyguardClockViewBinder.bind(
                this,
                constraintLayout,
                keyguardClockViewModel,
                clockInteractor,
                blueprintInteractor.get(),
                rootViewModel,
                aodBurnInViewModel,
            )
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        keyguardClockViewModel.currentClock.value?.let { clock ->
            constraintSet.applyDeltaFrom(buildConstraints(clock, constraintSet))
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        disposableHandle?.dispose()
    }

    private fun buildConstraints(
        clock: ClockController,
        constraintSet: ConstraintSet,
    ): ConstraintSet {
        // Add constraint between rootView and clockContainer
        applyDefaultConstraints(constraintSet)
        getNonTargetClockFace(clock).applyConstraints(constraintSet)
        getTargetClockFace(clock).applyConstraints(constraintSet)
        // Yasvara: a face may size its small clock itself; notifications start below it.
        val yasSmallFace = clock.smallClock.layout.views.firstOrNull() as? org.yasvara.clocks.ClockFaceView
        if (yasSmallFace != null) {
            val yasT = lockLayout.clockTransform.value.interpolatedForDoze(LockLayout.liveDozeAmount.value)
            yasSmallFace.setDynamicTransform(
                yasT.scaleX,
                yasT.scaleY,
                yasT.resizeMode == "dynamic",
                yasT.effect,
            )
            setNotificationStackDefaultTop(yasSmallFace.expectedSmallHeightPx())
        } else {
            constraintSet.getHeight(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL).let { height ->
                if (height > 0) setNotificationStackDefaultTop(height)
            }
        }

        // Add constraint between elements in clock and clock container
        return constraintSet.apply {
            setVisibility(getTargetClockFace(clock).views, VISIBLE)
            setVisibility(getNonTargetClockFace(clock).views, GONE)
            setAlpha(getTargetClockFace(clock).views, 1F)
            setAlpha(getNonTargetClockFace(clock).views, 0F)

            if (!keyguardClockViewModel.isLargeClockVisible.value) {
                if (keyguardClockViewModel.shouldDateWeatherBeBelowSmallClock.value) {
                    connect(
                        sharedR.id.bc_smartspace_view,
                        TOP,
                        sharedR.id.date_smartspace_view,
                        BOTTOM,
                    )
                } else {
                    connect(
                        sharedR.id.bc_smartspace_view,
                        TOP,
                        ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL,
                        BOTTOM,
                    )
                }
            }
            val rawYasT = lockLayout.clockTransform.value
            val yasT = rawYasT.interpolatedForDoze(LockLayout.liveDozeAmount.value)
            val isLarge = keyguardClockViewModel.isLargeClockVisible.value
            val burnScale =
                if (isLarge && aodBurnInViewModel.movement.value.scaleClockOnly) {
                    aodBurnInViewModel.movement.value.scale
                } else 1f
            val targetViews = getTargetClockFace(clock).views
            val isDynamic = yasT.resizeMode == "dynamic"
            if (!rawYasT.isIdentity()) {
                val density = context.resources.displayMetrics.density
                val txPx = ClockTransform.clockTxPx(yasT, density)
                val tyPx =
                    if (isLarge) ClockTransform.largeClockTyPx(yasT, density)
                    else ClockTransform.smallClockTyPx(yasT, density)
                val effAlpha =
                    if ("clock" in yasT.hiddenLayers) 0f else ClockTransform.effectAlpha(yasT.effect)
                targetViews.forEach { v ->
                    if (v is org.yasvara.clocks.ClockFaceView && isDynamic) {
                        v.setDynamicTransform(yasT.scaleX, yasT.scaleY, true, yasT.effect)
                        setScaleX(v.id, burnScale * v.dynamicOverflowScaleX)
                        setScaleY(v.id, burnScale * v.dynamicOverflowScaleY)
                    } else {
                        setScaleX(v.id, yasT.scaleX * burnScale)
                        setScaleY(v.id, yasT.scaleY * burnScale)
                    }
                    setTranslationX(v.id, txPx)
                    setTranslationY(v.id, tyPx)
                    setRotation(v.id, yasT.rotationDeg)
                    setAlpha(v.id, effAlpha)
                }
            } else {
                setScaleX(targetViews, burnScale)
                setScaleY(targetViews, burnScale)
                targetViews.forEach { v ->
                    setTranslationX(v.id, 0f)
                    setTranslationY(v.id, 0f)
                    setRotation(v.id, 0f)
                }
            }
        }
    }

    private fun getTargetClockFace(clock: ClockController): ClockFaceLayout =
        if (keyguardClockViewModel.isLargeClockVisible.value) clock.largeClock.layout
        else clock.smallClock.layout

    private fun getNonTargetClockFace(clock: ClockController): ClockFaceLayout =
        if (keyguardClockViewModel.isLargeClockVisible.value) clock.smallClock.layout
        else clock.largeClock.layout

    private fun constrainWeatherClockDateIconsBarrier(constraints: ConstraintSet) {
        constraints.apply {
            createBarrier(
                R.id.weather_clock_bc_smartspace_bottom,
                Barrier.BOTTOM,
                context.resources.getDimensionPixelSize(clocksR.dimen.enhanced_smartspace_height),
                (ClockViewIds.WEATHER_CLOCK_TIME),
            )
            if (
                rootViewModel.isNotifIconContainerVisible.value.value &&
                    keyguardClockViewModel.hasAodIcons.value
            ) {
                createBarrier(
                    ClockViewIds.WEATHER_CLOCK_DATE_BARRIER_BOTTOM,
                    Barrier.BOTTOM,
                    0,
                    *intArrayOf(
                        R.id.aod_notification_icon_container,
                        R.id.weather_clock_bc_smartspace_bottom,
                    ),
                )
            } else {
                createBarrier(
                    ClockViewIds.WEATHER_CLOCK_DATE_BARRIER_BOTTOM,
                    Barrier.BOTTOM,
                    0,
                    *intArrayOf(R.id.weather_clock_bc_smartspace_bottom),
                )
            }
        }
    }

    fun applyDefaultConstraints(constraints: ConstraintSet) {
        val guideline =
            if (keyguardClockViewModel.clockShouldBeCentered.value) PARENT_ID
            else R.id.split_shade_guideline
        constraints.apply {
            connect(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE, START, PARENT_ID, START)
            connect(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE, END, guideline, END)
            connect(
                ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE,
                BOTTOM,
                R.id.device_entry_icon_view,
                TOP,
            )
            val largeClockTopMargin =
                keyguardClockViewModel.getLargeClockTopMargin() +
                    context.resources.getDimensionPixelSize(
                        clocksR.dimen.enhanced_smartspace_height
                    )
            connect(
                ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE,
                TOP,
                PARENT_ID,
                TOP,
                largeClockTopMargin,
            )
            constrainWidth(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE, WRAP_CONTENT)

            // The following two lines make LOCKSCREEN_CLOCK_VIEW_LARGE is constrained to available
            // height when it goes beyond constraints; otherwise, it use WRAP_CONTENT
            constrainHeight(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE, WRAP_CONTENT)
            constrainMaxHeight(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE, 0)
            // Yasvara: continuous vertical bias (or TOP/BOTTOM fallback). In Vertical-Only mode
            // (settingValue == 2), default TOP bias sits higher so notifications clear cleanly below.
            val verticalOnly =
                android.provider.Settings.Secure.getIntForUser(
                    context.contentResolver,
                    android.provider.Settings.Secure.LOCKSCREEN_USE_DOUBLE_LINE_CLOCK,
                    1,
                    android.os.UserHandle.USER_CURRENT,
                ) == 2
            val rawBias =
                lockLayout.clockTransform.value.effectiveBiasY(lockLayout.clockPlacement.value)
            val effectiveBias =
                if (verticalOnly && lockLayout.clockTransform.value.biasY < 0f && lockLayout.clockPlacement.value == com.android.systemui.yasvara.ClockPlacement.TOP) {
                    0.14f
                } else {
                    rawBias
                }
            setVerticalBias(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE, effectiveBias)
            constrainWidth(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL, WRAP_CONTENT)
            constrainHeight(
                ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL,
                context.resources.getDimensionPixelSize(clocksR.dimen.small_clock_height),
            )
            connect(
                ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL,
                START,
                PARENT_ID,
                START,
                context.resources.getDimensionPixelSize(clocksR.dimen.clock_padding_start) +
                    context.resources.getDimensionPixelSize(
                        clocksR.dimen.status_view_margin_horizontal
                    ),
            )
            val smallClockTopMargin = keyguardClockViewModel.getSmallClockTopMargin()
            create(R.id.small_clock_guideline_top, ConstraintSet.HORIZONTAL_GUIDELINE)
            setGuidelineBegin(R.id.small_clock_guideline_top, smallClockTopMargin)
            connect(
                ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL,
                TOP,
                R.id.small_clock_guideline_top,
                BOTTOM,
            )

            // Explicitly clear pivot to force recalculate pivot instead of using legacy value
            setTransformPivot(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE, Float.NaN, Float.NaN)

            setNotificationStackDefaultTop(
                context.resources.getDimensionPixelSize(clocksR.dimen.small_clock_height)
            )
        }

        constrainWeatherClockDateIconsBarrier(constraints)
    }

    /** Places notifications below a small clock of [smallClockHeight] and its date line. */
    private fun setNotificationStackDefaultTop(smallClockHeight: Int) {
        val yasT = lockLayout.clockTransform.value
        val d = context.resources.displayMetrics.density
        val yasShift = yasT.notifOffsetYDp * d
        val smallClockBottom =
            (keyguardClockViewModel.getSmallClockTopMargin() + smallClockHeight + yasShift)
                .coerceAtLeast(80f * d)
        val marginBetweenSmartspaceAndNotification =
            context.resources.getDimensionPixelSize(
                R.dimen.keyguard_status_view_bottom_margin
            ) +
                if (context.resources.getBoolean(R.bool.config_use_large_screen_shade_header)) {
                    largeScreenHeaderHelperLazy.get().getLargeScreenHeaderHeight()
                } else {
                    0
                }

        if (keyguardClockViewModel.shouldDateWeatherBeBelowSmallClock.value) {
            val dateWeatherSmartspaceHeight =
                context.resources
                    .getDimensionPixelSize(clocksR.dimen.date_weather_view_height)
                    .toFloat()
            clockInteractor.setNotificationStackDefaultTop(
                smallClockBottom +
                    dateWeatherSmartspaceHeight +
                    marginBetweenSmartspaceAndNotification
            )
        } else {
            clockInteractor.setNotificationStackDefaultTop(
                (smallClockBottom + marginBetweenSmartspaceAndNotification)
            )
        }
    }
}
