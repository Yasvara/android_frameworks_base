/*
 * Copyright (C) 2021 The Android Open Source Project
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

package com.android.systemui.shade

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.IdRes
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Insets
import android.os.Bundle
import android.os.Trace
import android.os.Trace.TRACE_TAG_APP
import android.provider.AlarmClock
import android.view.DisplayCutout
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.constraintlayout.motion.widget.MotionLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.view.doOnLayout
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.app.animation.Interpolators
import com.android.app.displaylib.PerDisplayRepository
import com.android.compose.theme.PlatformTheme
import com.android.keyguard.AlphaOptimizedLinearLayout
import com.android.systemui.Dumpable
import com.android.systemui.Flags.notificationShadeBlur
import com.android.systemui.animation.ShadeInterpolation
import com.android.systemui.battery.BatteryMeterView.MODE_ESTIMATE
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.demomode.DemoMode
import com.android.systemui.demomode.DemoModeController
import com.android.systemui.display.dagger.SystemUIDisplaySubcomponent
import com.android.systemui.dump.DumpManager
import com.android.systemui.lifecycle.rememberViewModel
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.qs.ChipVisibilityListener
import com.android.systemui.qs.HeaderPrivacyIconsController
import com.android.systemui.res.R
import com.android.systemui.shade.ShadeHeaderController.Companion.HEADER_TRANSITION_ID
import com.android.systemui.shade.ShadeHeaderController.Companion.LARGE_SCREEN_HEADER_CONSTRAINT
import com.android.systemui.shade.ShadeHeaderController.Companion.LARGE_SCREEN_HEADER_TRANSITION_ID
import com.android.systemui.shade.ShadeHeaderController.Companion.QQS_HEADER_CONSTRAINT
import com.android.systemui.shade.ShadeHeaderController.Companion.QS_HEADER_CONSTRAINT
import com.android.systemui.shade.ShadeViewProviderModule.Companion.SHADE_HEADER
import com.android.systemui.shade.carrier.ShadeCarrierGroup
import com.android.systemui.shade.carrier.ShadeCarrierGroupController
import com.android.systemui.shade.data.repository.ShadeDisplaysRepository
import com.android.systemui.statusbar.phone.StatusBarLocation
import com.android.systemui.statusbar.phone.StatusIconContainer
import com.android.systemui.statusbar.phone.StatusOverlayHoverListenerFactory
import com.android.systemui.statusbar.phone.domain.interactor.IsAreaDark
import com.android.systemui.statusbar.phone.ui.StatusBarIconController
import com.android.systemui.statusbar.phone.ui.TintedIconManager
import com.android.systemui.statusbar.pipeline.battery.ui.composable.BatteryWithPercent
import com.android.systemui.statusbar.pipeline.battery.ui.viewmodel.BatteryViewModel
import com.android.systemui.statusbar.pipeline.shared.ui.view.SystemStatusIconsLayoutHelper
import com.android.systemui.statusbar.policy.Clock
import com.android.systemui.statusbar.policy.ConfigurationController
import com.android.systemui.statusbar.policy.NextAlarmController
import com.android.systemui.statusbar.policy.VariableDateView
import com.android.systemui.statusbar.policy.VariableDateViewController
import com.android.systemui.util.ViewController
import com.android.systemui.yasvara.theme.YasKacaState
import dagger.Lazy
import java.io.PrintWriter
import javax.inject.Inject
import javax.inject.Named
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Controller for QS header.
 *
 * [header] is a [MotionLayout] that has two transitions:
 * * [HEADER_TRANSITION_ID]: [QQS_HEADER_CONSTRAINT] <-> [QS_HEADER_CONSTRAINT] for portrait
 *   handheld device configuration.
 * * [LARGE_SCREEN_HEADER_TRANSITION_ID]: [LARGE_SCREEN_HEADER_CONSTRAINT] for all other
 *   configurations
 */
@SysUISingleton
class ShadeHeaderController
@Inject
constructor(
    @Named(SHADE_HEADER) private val header: MotionLayout,
    private val statusBarIconController: StatusBarIconController,
    private val tintedIconManagerFactory: TintedIconManager.Factory,
    private val privacyIconsController: HeaderPrivacyIconsController,
    private val perDisplaySubcomponentRepo: PerDisplayRepository<SystemUIDisplaySubcomponent>,
    @ShadeDisplayAware private val configurationController: ConfigurationController,
    @ShadeDisplayAware private val context: Context,
    private val shadeDisplaysRepositoryLazy: Lazy<ShadeDisplaysRepository>,
    private val variableDateViewControllerFactory: VariableDateViewController.Factory,
    private val unifiedBatteryViewModelFactory: BatteryViewModel.BasedOnUserSetting.Factory,
    private val dumpManager: DumpManager,
    private val shadeCarrierGroupControllerBuilder: ShadeCarrierGroupController.Builder,
    private val combinedShadeHeadersConstraintManager: CombinedShadeHeadersConstraintManager,
    private val demoModeController: DemoModeController,
    private val qsBatteryModeController: QsBatteryModeController,
    private val nextAlarmController: NextAlarmController,
    private val activityStarter: ActivityStarter,
    private val statusOverlayHoverListenerFactory: StatusOverlayHoverListenerFactory,
) : ViewController<View>(header), Dumpable {

    private val statusBarContentInsetsProvider
        get() =
            perDisplaySubcomponentRepo[shadeDisplaysRepositoryLazy.get().pendingDisplayId.value]
                ?.statusBarContentInsetsProvider

    companion object {
        const val TRACK_NAME = "ShadeHeaderController"

        /** IDs for transitions and constraints for the [MotionLayout]. */
        @VisibleForTesting internal val HEADER_TRANSITION_ID = R.id.header_transition

        @VisibleForTesting
        internal val LARGE_SCREEN_HEADER_TRANSITION_ID = R.id.large_screen_header_transition
        @VisibleForTesting internal val QQS_HEADER_CONSTRAINT = R.id.qqs_header_constraint
        @VisibleForTesting internal val QS_HEADER_CONSTRAINT = R.id.qs_header_constraint

        @VisibleForTesting
        internal val LARGE_SCREEN_HEADER_CONSTRAINT = R.id.large_screen_header_constraint

        @VisibleForTesting internal val DEFAULT_CLOCK_INTENT = Intent(AlarmClock.ACTION_SHOW_ALARMS)

        private fun Int.stateToString() =
            when (this) {
                QQS_HEADER_CONSTRAINT -> "QQS Header"
                QS_HEADER_CONSTRAINT -> "QS Header"
                LARGE_SCREEN_HEADER_CONSTRAINT -> "Large Screen Header"
                else -> "Unknown state $this"
            }
    }

    var shadeCollapseAction: Runnable? = null

    private lateinit var iconManager: TintedIconManager
    private lateinit var carrierIconSlots: List<String>
    private lateinit var mShadeCarrierGroupController: ShadeCarrierGroupController

    private val clock: Clock = header.requireViewById(R.id.clock)
    private val date: TextView = header.requireViewById(R.id.date)
    private val iconContainer: StatusIconContainer = header.requireViewById(R.id.statusIcons)
    private val mShadeCarrierGroup: ShadeCarrierGroup = header.requireViewById(R.id.carrier_group)
    private val systemIconsHoverContainer: View =
        header.requireViewById(R.id.hover_system_icons_container)
    private val shadeHeaderSystemIcons: View =
        header.requireViewById(R.id.shade_header_system_icons)
    private var yasCustomConstraintsApplied = false
    private var yasCustomHeaderSuppressed = false
    private var hoverListenerDisposableHandle: DisposableHandle? = null

    private var roundedCorners = 0
    private var cutout: DisplayCutout? = null
    private var lastInsets: WindowInsets? = null
    private var nextAlarmIntent: PendingIntent? = null

    private val showBatteryEstimate = MutableStateFlow(false)

    private var qsDisabled = false
    private var visible = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            updateListeners()
        }

    private var customizing = false
        set(value) {
            if (field != value) {
                field = value
                updateVisibility()
            }
        }

    /**
     * Whether the QQS/QS part of the shade is visible. This is particularly important in
     * Lockscreen, as the shade is visible but QS is not.
     */
    var qsVisible = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            onShadeExpandedChanged()
        }

    /**
     * Whether we are in a configuration with large screen width. In this case, the header is a
     * single line.
     */
    var largeScreenActive = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            onHeaderStateChanged()
            updateIgnoredSlots()
        }

    /** Expansion fraction of the QQS/QS shade. This is not the expansion between QQS <-> QS. */
    var shadeExpandedFraction = -1f
        set(value) {
            if (field != value) {
                field = value
                if (isCustomSkinActive()) {
                    syncYasHyperOs4HeaderSuppression()
                } else if (qsVisible) {
                    header.alpha = ShadeInterpolation.getContentAlpha(value)
                }
                if (qsVisible) {
                    updateIgnoredSlots()
                }
            }
        }

    /** Expansion fraction of the QQS <-> QS animation. */
    var qsExpandedFraction = -1f
        set(value) {
            if (field != value) {
                field = value
                if (visible) {
                    iconContainer.setQsExpansionTransitioning(value > 0f && value < 1.0f)
                    updatePosition()
                    updateIgnoredSlots()
                } else if (isCustomSkinActive()) {
                    syncYasHyperOs4HeaderSuppression()
                }
            }
        }

    /** Current scroll of QS. */
    var qsScrollY = 0
        set(value) {
            if (field != value) {
                field = value
                updateScrollY()
            }
        }

    private val insetListener = View.OnApplyWindowInsetsListener { view, insets ->
        val windowInsets = WindowInsets(insets)
        if (windowInsets != lastInsets) {
            updateConstraintsForInsets(view as MotionLayout, insets)
            lastInsets = windowInsets
            view.onApplyWindowInsets(insets)
        } else {
            insets
        }
    }

    private var singleCarrier = false

    private val demoModeReceiver =
        object : DemoMode {
            override fun demoCommands() = listOf(DemoMode.COMMAND_CLOCK)

            override fun dispatchDemoCommand(command: String, args: Bundle) =
                clock.dispatchDemoCommand(command, args)

            override fun onDemoModeStarted() = clock.onDemoModeStarted()

            override fun onDemoModeFinished() = clock.onDemoModeFinished()
        }

    private val chipVisibilityListener: ChipVisibilityListener =
        object : ChipVisibilityListener {
            override fun onChipVisibilityRefreshed(visible: Boolean) {
                // If the privacy chip is visible, we hide the status icons and battery remaining
                // icon, only in QQS.
                val update =
                    combinedShadeHeadersConstraintManager.privacyChipVisibilityConstraints(visible)
                header.updateAllConstraints(update)
            }
        }

    private val configurationControllerListener =
        object : ConfigurationController.ConfigurationListener {
            override fun onConfigChanged(newConfig: Configuration?) {
                val left =
                    header.resources.getDimensionPixelSize(
                        R.dimen.large_screen_shade_header_left_padding
                    )
                header.setPadding(
                    left,
                    header.paddingTop,
                    header.paddingRight,
                    header.paddingBottom,
                )
                systemIconsHoverContainer.setPaddingRelative(
                    resources.getDimensionPixelSize(
                        R.dimen.hover_system_icons_container_padding_start
                    ),
                    resources.getDimensionPixelSize(
                        R.dimen.hover_system_icons_container_padding_top
                    ),
                    resources.getDimensionPixelSize(
                        R.dimen.hover_system_icons_container_padding_end
                    ),
                    resources.getDimensionPixelSize(
                        R.dimen.hover_system_icons_container_padding_bottom
                    ),
                )
            }

            override fun onDensityOrFontScaleChanged() {
                clock.setTextAppearance(R.style.TextAppearance_QS_Status)
                date.setTextAppearance(R.style.TextAppearance_QS_Status)
                mShadeCarrierGroup.updateTextAppearanceAndTint(
                    R.style.TextAppearance_QS_Status,
                    getFgColor(),
                    getBgColor(),
                )
                loadConstraints()
                header.minHeight =
                    resources.getDimensionPixelSize(R.dimen.large_screen_shade_header_min_height)
                lastInsets?.let { updateConstraintsForInsets(header, it) }
                updateResources()
                updateCarrierGroupPadding()
                statusBarIconController.reloadIconGroupLayoutParams(iconManager)
            }

            override fun onThemeChanged() {
                updateColors()
            }

            override fun onUiModeChanged() {
                updateColors()
            }
        }

    private val nextAlarmCallback = NextAlarmController.NextAlarmChangeCallback { nextAlarm ->
        nextAlarmIntent = nextAlarm?.showIntent
    }

    override fun onInit() {
        variableDateViewControllerFactory.create(date as VariableDateView).init()

        val fgColor = getFgColor()
        val bgColor = getBgColor()

        iconManager = tintedIconManagerFactory.create(iconContainer, StatusBarLocation.QS)
        iconManager.setTint(fgColor, bgColor)

        // Configure the correct margins for the system icon container
        val statusIcons = mView.requireViewById<AlphaOptimizedLinearLayout>(R.id.statusIcons)
        SystemStatusIconsLayoutHelper.configurePaddingForNewStatusBarIcons(statusIcons)

        // Configure the compose battery view
        val batteryComposeView = createBatteryComposeView()
        mView.requireViewById<ViewGroup>(R.id.hover_system_icons_container).apply {
            addView(batteryComposeView, -1)
        }

        batteryComposeView.setOnClickListener { launchBatteryActivity() }

        carrierIconSlots =
            listOf(
                header.context.getString(com.android.internal.R.string.status_bar_mobile),
                header.context.getString(com.android.internal.R.string.status_bar_stacked_mobile),
            )
        mShadeCarrierGroupController =
            shadeCarrierGroupControllerBuilder.setShadeCarrierGroup(mShadeCarrierGroup).build()

        privacyIconsController.onParentVisible()
    }

    private fun getBgColor() =
        if (notificationShadeBlur()) {
            header.context.getColor(R.color.shade_header_text_color_bg)
        } else {
            android.graphics.Color.BLACK
        }

    private fun getFgColor() =
        if (notificationShadeBlur()) {
            header.context.getColor(R.color.shade_header_text_color)
        } else {
            android.graphics.Color.WHITE
        }

    private fun createBatteryComposeView(): ComposeView {
        return ComposeView(mView.context).apply {
            setContent {
                PlatformTheme {
                    id = R.id.battery_meter_composable_view
                    val showBatteryEstimate by showBatteryEstimate.collectAsStateWithLifecycle()
                    val dark = isSystemInDarkTheme()
                    val viewModel =
                        rememberViewModel(traceName = "UnifiedBattery") {
                            unifiedBatteryViewModelFactory.create()
                        }
                    BatteryWithPercent(
                        modifier = Modifier.wrapContentSize(),
                        viewModel = viewModel,
                        isDarkProvider = { IsAreaDark { dark } },
                        showPercent = viewModel.isBatteryPercentSettingEnabled,
                        showEstimate = showBatteryEstimate,
                    )
                }
            }
        }
    }

    override fun onViewAttached() {
        privacyIconsController.chipVisibilityListener = chipVisibilityListener
        updateVisibility()
        updateTransition()
        updateCarrierGroupPadding()

        header.setOnApplyWindowInsetsListener(insetListener)

        clock.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val newPivot = if (v.isLayoutRtl) v.width.toFloat() else 0f
            v.pivotX = newPivot
            v.pivotY = v.height.toFloat() / 2
        }
        clock.setOnClickListener { launchClockActivity() }

        dumpManager.registerDumpable(this)
        configurationController.addCallback(configurationControllerListener)
        demoModeController.addCallback(demoModeReceiver)
        statusBarIconController.addIconGroup(iconManager)
        nextAlarmController.addCallback(nextAlarmCallback)
        val hoverListener =
            statusOverlayHoverListenerFactory.createListener(systemIconsHoverContainer)
        hoverListenerDisposableHandle = hoverListener.start()
        systemIconsHoverContainer.setOnHoverListener(hoverListener)
    }

    override fun onViewDetached() {
        clock.setOnClickListener(null)
        privacyIconsController.chipVisibilityListener = null
        dumpManager.unregisterDumpable(this::class.java.simpleName)
        configurationController.removeCallback(configurationControllerListener)
        demoModeController.removeCallback(demoModeReceiver)
        statusBarIconController.removeIconGroup(iconManager)
        nextAlarmController.removeCallback(nextAlarmCallback)
        systemIconsHoverContainer.setOnHoverListener(null)
        hoverListenerDisposableHandle?.dispose()
        hoverListenerDisposableHandle = null
    }

    fun disable(state1: Int, state2: Int, animate: Boolean) {
        val disabled = state2 and StatusBarManager.DISABLE2_QUICK_SETTINGS != 0
        if (disabled == qsDisabled) return
        qsDisabled = disabled
        updateVisibility()
    }

    fun startCustomizingAnimation(show: Boolean, duration: Long) {
        header
            .animate()
            .setDuration(duration)
            .alpha(if (show) 0f else 1f)
            .setInterpolator(if (show) Interpolators.ALPHA_OUT else Interpolators.ALPHA_IN)
            .setListener(CustomizerAnimationListener(show))
            .start()
    }

    private fun launchBatteryActivity() {
        activityStarter.postStartActivityDismissingKeyguard(
            Intent(Intent.ACTION_POWER_USAGE_SUMMARY), 0
        )
    }

    @VisibleForTesting
    internal fun launchClockActivity() {
        if (nextAlarmIntent != null) {
            activityStarter.postStartActivityDismissingKeyguard(nextAlarmIntent)
        } else {
            activityStarter.postStartActivityDismissingKeyguard(DEFAULT_CLOCK_INTENT, 0 /*delay */)
        }
    }

    private fun loadConstraints() {
        // Use resources.getXml instead of passing the resource id due to bug b/205018300
        header
            .getConstraintSet(QQS_HEADER_CONSTRAINT)
            .load(context, resources.getXml(R.xml.qqs_header))
        header
            .getConstraintSet(QS_HEADER_CONSTRAINT)
            .load(context, resources.getXml(R.xml.qs_header))
        header
            .getConstraintSet(LARGE_SCREEN_HEADER_CONSTRAINT)
            .load(context, resources.getXml(R.xml.large_screen_shade_header))
    }

    private fun updateColors() {
        clock.setTextAppearance(R.style.TextAppearance_QS_Status)
        date.setTextAppearance(R.style.TextAppearance_QS_Status)
        mShadeCarrierGroup.updateTextAppearanceAndTint(
            R.style.TextAppearance_QS_Status,
            getFgColor(),
            getBgColor(),
        )
        iconManager.setTint(getFgColor(), getBgColor())
    }

    private fun updateCarrierGroupPadding() {
        clock.doOnLayout {
            val maxClockWidth =
                (clock.width * resources.getFloat(R.dimen.qqs_expand_clock_scale)).toInt()
            mShadeCarrierGroup.setPaddingRelative(maxClockWidth, 0, 0, 0)
        }
    }

    private fun updateConstraintsForInsets(view: MotionLayout, insets: WindowInsets) {
        val insetsProvider = statusBarContentInsetsProvider ?: return
        val cutout = insets.displayCutout.also { this.cutout = it }

        val sbInsets: Insets = insetsProvider.getStatusBarContentInsetsForCurrentRotation()
        val cutoutLeft = sbInsets.left
        val cutoutRight = sbInsets.right
        val hasCornerCutout: Boolean = insetsProvider.currentRotationHasCornerCutout()
        updateQQSPaddings()
        // Set these guides as the left/right limits for content that lives in the top row, using
        // cutoutLeft and cutoutRight
        var changes =
            combinedShadeHeadersConstraintManager.edgesGuidelinesConstraints(
                if (view.isLayoutRtl) cutoutRight else cutoutLeft,
                header.paddingStart,
                if (view.isLayoutRtl) cutoutLeft else cutoutRight,
                header.paddingEnd,
            )

        if (cutout != null) {
            val topCutout = cutout.boundingRectTop
            if (topCutout.isEmpty || hasCornerCutout) {
                changes += combinedShadeHeadersConstraintManager.emptyCutoutConstraints()
            } else {
                changes +=
                    combinedShadeHeadersConstraintManager.centerCutoutConstraints(
                        view.isLayoutRtl,
                        (view.width - view.paddingLeft - view.paddingRight - topCutout.width()) / 2,
                    )
            }
        } else {
            changes += combinedShadeHeadersConstraintManager.emptyCutoutConstraints()
        }

        view.setPadding(view.paddingLeft, sbInsets.top, view.paddingRight, view.paddingBottom)
        view.updateAllConstraints(changes)
        yasCustomConstraintsApplied = false
        syncYasHyperOs4HeaderSuppression()
        updateBatteryMode()
    }

    private fun updateBatteryMode() {
        qsBatteryModeController.getBatteryMode(cutout, qsExpandedFraction)?.let {
            showBatteryEstimate.value = it == MODE_ESTIMATE
        }
    }

    private fun isCustomSkinActive(): Boolean =
        !largeScreenActive && YasKacaState.qsConfig.isCustomSkinActive

    private fun isCustomControlCenterHeaderActive(): Boolean =
        isCustomSkinActive() && qsExpandedFraction > 0.05f

    /**
     * HyperOS 4 Notification Shade (Reference Photo 1 right) has ZERO status bar icons / battery —
     * only Big Clock + Date + Carrier rendered by `YasNotificationShadeHeader`.
     */
    private fun shouldHideHeaderForCustomNotifShade(): Boolean =
        isCustomSkinActive() &&
            !isCustomControlCenterHeaderActive() &&
            YasKacaState.qsConfig.style != "coloros"

    private fun syncYasCustomVisibilityModes(customSkin: Boolean) {
        if (yasCustomConstraintsApplied == customSkin) return
        yasCustomConstraintsApplied = customSkin
        val mode =
            if (customSkin) ConstraintSet.VISIBILITY_MODE_IGNORE
            else ConstraintSet.VISIBILITY_MODE_NORMAL
        val vis = if (customSkin) View.GONE else View.VISIBLE
        val a = if (customSkin) 0f else 1f
        header.getConstraintSet(QQS_HEADER_CONSTRAINT)?.let { cs ->
            cs.setVisibilityMode(R.id.clock, mode)
            cs.setVisibilityMode(R.id.date, mode)
            cs.setVisibilityMode(R.id.carrier_group, mode)
            cs.setVisibility(R.id.clock, vis)
            cs.setVisibility(R.id.date, vis)
            cs.setVisibility(R.id.carrier_group, vis)
            cs.setAlpha(R.id.clock, a)
            cs.setAlpha(R.id.date, a)
            cs.setAlpha(R.id.carrier_group, a)
            header.updateState(QQS_HEADER_CONSTRAINT, cs)
        }
        header.getConstraintSet(QS_HEADER_CONSTRAINT)?.let { cs ->
            cs.setVisibilityMode(R.id.clock, mode)
            cs.setVisibilityMode(R.id.date, mode)
            cs.setVisibilityMode(R.id.carrier_group, mode)
            cs.setVisibility(R.id.clock, vis)
            cs.setVisibility(R.id.date, vis)
            cs.setVisibility(R.id.carrier_group, vis)
            cs.setAlpha(R.id.clock, a)
            cs.setAlpha(R.id.date, a)
            cs.setAlpha(R.id.carrier_group, a)
            header.updateState(QS_HEADER_CONSTRAINT, cs)
        }
    }

    private fun syncYasHyperOs4HeaderSuppression() {
        val customSkin = isCustomSkinActive()
        if (!customSkin && !yasCustomHeaderSuppressed && !yasCustomConstraintsApplied) {
            return
        }
        val isColorOs = YasKacaState.qsConfig.style == "coloros"
        syncYasCustomVisibilityModes(customSkin)

        if (!customSkin) {
            yasCustomHeaderSuppressed = false
            clock.isClickable = true
            if (header.translationX != 0f) header.translationX = 0f
            if (header.translationY != 0f) header.translationY = 0f
            if (header.scaleX != 1f) {
                header.scaleX = 1f
                header.scaleY = 1f
            }
            header.progress = qsExpandedFraction.coerceIn(0f, 1f)
            return
        }
        yasCustomHeaderSuppressed = true

        // Custom skins (HyperOS 4 & ColorOS 16) render their own Date / Carrier / Big Clock in
        // Compose; keep ONLY live AOSP `shade_header_system_icons` (Wi-Fi/Signal/Battery) in
        // QQS single-row mode (progress = 0f) and place it mathematically on Row 2 right!
        if (clock.visibility != View.GONE) clock.visibility = View.GONE
        if (date.visibility != View.GONE) date.visibility = View.GONE
        if (mShadeCarrierGroup.visibility != View.GONE) mShadeCarrierGroup.visibility = View.GONE
        if (clock.alpha != 0f) clock.alpha = 0f
        if (date.alpha != 0f) date.alpha = 0f
        if (mShadeCarrierGroup.alpha != 0f) mShadeCarrierGroup.alpha = 0f
        clock.isClickable = false
        if (header.scrollY != 0) header.scrollY = 0

        val density = resources.displayMetrics.density
        val iconsTopPx =
            shadeHeaderSystemIcons.top.takeIf { it > 0 } ?: (15f * density).toInt()
        val qsP = qsExpandedFraction.coerceIn(0f, 1f)
        val shadeP = if (shadeExpandedFraction >= 0f) shadeExpandedFraction.coerceIn(0f, 1f) else 1f
        val isHorizontalSwitch = YasKacaState.isHorizontalSwitching

        // Live-verified RE coordinate alignment (COS_CPH2841: top=34dp; HOS4: top=42dp):
        // - ColorOS 16: stays locked continuously at y=86dp (alpha=baseAlpha, tx=0) across BOTH
        //   CC and Notification Shade (0px jump, 0 flicker during horizontal switch!).
        // - HyperOS 4: belongs to Control Center header (`ControlCenterHeaderView`), so during
        //   Notif (qsP=0) <-> CC (qsP=1) horizontal switch it smoothly fades & glides horizontally
        //   in exact lockstep with `HyperOs4ControlCenterRoot` (140dp slide + smooth alpha, NEVER
        //   hard-snapping on/off!), and during vertical CC pull-down it morphs from top-right!
        if (isColorOs) {
            val effectiveP =
                if (!isHorizontalSwitch && YasKacaState.isPullingControlCenter) {
                    minOf(shadeP, qsP)
                } else {
                    shadeP
                }
            val baseAlpha = (effectiveP / 0.24f).coerceIn(0f, 1f)
            val targetTy = (86f * density) - iconsTopPx
            if (header.alpha != baseAlpha) header.alpha = baseAlpha
            if (header.translationX != 0f) header.translationX = 0f
            if (header.translationY != targetTy) header.translationY = targetTy
            if (header.scaleX != 1f) {
                header.scaleX = 1f
                header.scaleY = 1f
            }
        } else {
            val verticalPull = minOf(shadeP, qsP)
            val ccReveal =
                if (isHorizontalSwitch) {
                    ((qsP - 0.04f) / 0.32f).coerceIn(0f, 1f)
                } else if (YasKacaState.isPullingControlCenter || qsP > 0.04f) {
                    (verticalPull / 0.24f).coerceIn(0f, 1f)
                } else {
                    0f
                }
            val smoothAlpha = ccReveal.coerceIn(0f, 1f)
            val isRtl = header.isLayoutRtl
            val enterSign = if (YasKacaState.qsConfig.swapSplitSides == isRtl) 1f else -1f
            val targetTx =
                if (isHorizontalSwitch) (1f - ccReveal) * enterSign * (140f * density) else 0f
            val pullP = (verticalPull / 0.45f).coerceIn(0f, 1f)
            val pullInv = 1f - pullP
            val pullEased = 1f - pullInv * pullInv * pullInv
            val pullOffsetY = if (!isHorizontalSwitch) (1f - pullEased) * (-16f * density) else 0f
            val targetTy = (66f * density) - iconsTopPx + pullOffsetY
            val targetScale = if (!isHorizontalSwitch) 0.78f + 0.22f * pullEased else 1f

            if (header.alpha != smoothAlpha) header.alpha = smoothAlpha
            if (header.translationX != targetTx) header.translationX = targetTx
            if (header.translationY != targetTy) header.translationY = targetTy
            header.pivotX = if (isRtl) 0f else header.width.toFloat()
            header.pivotY = (66f * density)
            if (header.scaleX != targetScale) {
                header.scaleX = targetScale
                header.scaleY = targetScale
            }
        }
    }

    private fun updateScrollY() {
        if (!largeScreenActive) {
            header.scrollY = if (isCustomControlCenterHeaderActive()) 0 else qsScrollY
        }
    }

    private fun onShadeExpandedChanged() {
        if (qsVisible) {
            privacyIconsController.startListening()
        } else {
            privacyIconsController.stopListening()
        }
        updateVisibility()
        updatePosition()
    }

    private fun onHeaderStateChanged() {
        updateTransition()
    }

    /**
     * If not using [combinedHeaders] this should only be visible on large screen. Else, it should
     * be visible any time the QQS/QS shade is open.
     */
    private fun updateVisibility() {
        val visibility =
            if (qsDisabled) {
                View.GONE
            } else if (qsVisible && !customizing) {
                View.VISIBLE
            } else {
                View.INVISIBLE
            }
        if (header.visibility != visibility) {
            header.visibility = visibility
            visible = visibility == View.VISIBLE
        }
        syncYasHyperOs4HeaderSuppression()
    }

    private fun updateTransition() {
        if (largeScreenActive) {
            logInstantEvent("Large screen constraints set")
            header.setTransition(LARGE_SCREEN_HEADER_TRANSITION_ID)
            systemIconsHoverContainer.isClickable = true
            systemIconsHoverContainer.setOnClickListener { shadeCollapseAction?.run() }
        } else {
            logInstantEvent("Small screen constraints set")
            header.setTransition(HEADER_TRANSITION_ID)
            systemIconsHoverContainer.setOnClickListener(null)
            systemIconsHoverContainer.isClickable = false
        }

        lastInsets?.let { updateConstraintsForInsets(header, it) }

        header.jumpToState(header.startState)
        updatePosition()
        updateScrollY()
    }

    private fun updatePosition() {
        if (!largeScreenActive && visible) {
            logInstantEvent("updatePosition: $qsExpandedFraction")
            val customSkin = isCustomSkinActive()
            // Keep compact single-row QQS layout (progress = 0f) in custom skins so
            // `shade_header_system_icons` aligns cleanly onto Row 2 without colliding with Hero cards.
            header.progress = if (customSkin) 0f else qsExpandedFraction
            syncYasHyperOs4HeaderSuppression()
            updateBatteryMode()
        }
    }

    private fun logInstantEvent(message: String) {
        Trace.instantForTrack(TRACE_TAG_APP, "LargeScreenHeaderController", message)
    }

    private fun updateListeners() {
        mShadeCarrierGroupController.setListening(visible)
        if (visible) {
            singleCarrier = mShadeCarrierGroupController.isSingleCarrier
            updateIgnoredSlots()
            mShadeCarrierGroupController.setOnSingleCarrierChangedListener {
                singleCarrier = it
                updateIgnoredSlots()
            }
        } else {
            mShadeCarrierGroupController.setOnSingleCarrierChangedListener(null)
        }
    }

    private fun updateIgnoredSlots() {
        // switching from QQS to QS state halfway through the transition
        if (!largeScreenActive && (singleCarrier || qsExpandedFraction < 0.5)) {
            iconContainer.removeIgnoredSlots(carrierIconSlots)
        } else {
            iconContainer.addIgnoredSlots(carrierIconSlots)
        }
    }

    private fun updateResources() {
        roundedCorners = resources.getDimensionPixelSize(R.dimen.rounded_corner_content_padding)
        val padding = resources.getDimensionPixelSize(R.dimen.qs_panel_padding)
        header.setPadding(padding, header.paddingTop, padding, header.paddingBottom)
        updateQQSPaddings()
        qsBatteryModeController.updateResources()
    }

    private fun updateQQSPaddings() {
        val clockPaddingStart =
            resources.getDimensionPixelSize(R.dimen.status_bar_left_clock_starting_padding)
        val clockPaddingEnd =
            resources.getDimensionPixelSize(R.dimen.status_bar_left_clock_end_padding)
        clock.setPaddingRelative(
            clockPaddingStart,
            clock.paddingTop,
            clockPaddingEnd,
            clock.paddingBottom,
        )
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        pw.println("visible: $visible")
        pw.println("shadeExpanded: $qsVisible")
        pw.println("shadeExpandedFraction: $shadeExpandedFraction")
        pw.println("active: $largeScreenActive")
        pw.println("qsExpandedFraction: $qsExpandedFraction")
        pw.println("qsScrollY: $qsScrollY")
        pw.println("currentState: ${header.currentState.stateToString()}")
    }

    private fun MotionLayout.updateConstraints(@IdRes state: Int, update: ConstraintChange) {
        val constraints = getConstraintSet(state)
        constraints.update()
        updateState(state, constraints)
    }

    /**
     * Updates the [ConstraintSet] for the case of combined headers.
     *
     * Only non-`null` changes are applied to reduce the number of rebuilding in the [MotionLayout].
     */
    private fun MotionLayout.updateAllConstraints(updates: ConstraintsChanges) {
        if (updates.qqsConstraintsChanges != null) {
            updateConstraints(QQS_HEADER_CONSTRAINT, updates.qqsConstraintsChanges)
        }
        if (updates.qsConstraintsChanges != null) {
            updateConstraints(QS_HEADER_CONSTRAINT, updates.qsConstraintsChanges)
        }
        if (updates.largeScreenConstraintsChanges != null) {
            updateConstraints(LARGE_SCREEN_HEADER_CONSTRAINT, updates.largeScreenConstraintsChanges)
        }
    }

    @VisibleForTesting internal fun simulateViewDetached() = this.onViewDetached()

    inner class CustomizerAnimationListener(private val enteringCustomizing: Boolean) :
        AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: Animator) {
            super.onAnimationEnd(animation)
            header.animate().setListener(null)
            if (enteringCustomizing) {
                customizing = true
            }
        }

        override fun onAnimationStart(animation: Animator) {
            super.onAnimationStart(animation)
            if (!enteringCustomizing) {
                customizing = false
            }
        }
    }
}
