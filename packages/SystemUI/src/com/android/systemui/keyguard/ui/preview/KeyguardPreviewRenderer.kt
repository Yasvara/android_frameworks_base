/*
 * Copyright (C) 2022 The Android Open Source Project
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

package com.android.systemui.keyguard.ui.preview

import android.app.ThemeManager
import android.app.WallpaperColors
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.content.theming.ThemeStyle
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.gui.EarlyWakeupInfo
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.provider.Settings
import android.util.Log
import android.view.Display.DEFAULT_DISPLAY
import android.view.DisplayInfo
import android.view.Gravity
import android.view.LayoutInflater
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.InputTransferToken
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.constraintlayout.widget.ConstraintSet.PARENT_ID
import androidx.constraintlayout.widget.ConstraintSet.START
import androidx.constraintlayout.widget.ConstraintSet.TOP
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.android.app.tracing.coroutines.runBlockingTraced as runBlocking
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.keyguard.ClockEventController
import com.android.keyguard.KeyguardSliceView
import com.android.systemui.Flags
import com.android.systemui.animation.view.LaunchableImageView
import com.android.systemui.biometrics.domain.interactor.UdfpsOverlayInteractor
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.compose.ComposeInitializer
import com.android.systemui.customization.clocks.R as clocksR
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.dagger.qualifiers.MainImmediate
import com.android.systemui.keyguard.shared.model.ClockSizeSetting
import com.android.systemui.keyguard.ui.binder.KeyguardPreviewClockViewBinder
import com.android.systemui.keyguard.ui.binder.KeyguardPreviewSmartspaceViewBinder
import com.android.systemui.keyguard.ui.binder.KeyguardQuickAffordanceViewBinder
import com.android.systemui.keyguard.ui.view.KeyguardRootView
import com.android.systemui.keyguard.ui.view.layout.sections.DefaultShortcutsSection
import com.android.systemui.keyguard.ui.viewmodel.KeyguardPreviewClockViewModel
import com.android.systemui.keyguard.ui.viewmodel.KeyguardPreviewSmartspaceViewModel
import com.android.systemui.keyguard.ui.viewmodel.KeyguardPreviewViewModel
import com.android.systemui.keyguard.ui.viewmodel.KeyguardQuickAffordancesCombinedViewModel
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.monet.ColorScheme
import com.android.systemui.plugins.keyguard.data.model.WeatherData
import com.android.systemui.plugins.keyguard.ui.clocks.ClockAxisStyle
import com.android.systemui.plugins.keyguard.ui.clocks.ClockController
import com.android.systemui.plugins.keyguard.ui.clocks.ThemeConfig
import com.android.systemui.res.R
import com.android.systemui.shared.clocks.ClockRegistry
import com.android.systemui.shared.keyguard.shared.model.KeyguardQuickAffordanceSlots
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_CLOCK_ID
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_FULL_LOCK_SCREEN
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_HOST_CALLBACK
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_INITIALLY_SELECTED_SLOT_ID
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_NOTIFICATION_TOP
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.KEY_YAS_BOUNDS
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.MESSAGE_ID_LAYOUT
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.MESSAGE_ID_YAS_BOUNDS
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.YAS_ELEMENT_AOD_NOTIFS
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.YAS_ELEMENT_CHARGING
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.YAS_ELEMENT_CLOCK
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.YAS_ELEMENT_DATE
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.YAS_ELEMENT_END_SHORTCUT
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.YAS_ELEMENT_START_SHORTCUT
import com.android.systemui.shared.quickaffordance.shared.model.KeyguardPreviewConstants.YAS_ELEMENT_UDFPS
import com.android.systemui.shared.system.BlurUtils.isLockscreenBlurEnabled
import com.android.systemui.statusbar.KeyguardIndicationController
import com.android.systemui.statusbar.lockscreen.LockscreenSmartspaceController
import com.android.systemui.statusbar.phone.KeyguardStatusBarPreviewBinder
import com.android.systemui.util.kotlin.DisposableHandles
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.utils.lifecycle.repeatOnLifecycle
import com.android.systemui.yasvara.ClockPlacement
import com.android.systemui.yasvara.ClockTransform
import com.android.systemui.yasvara.DepthRepository
import com.android.systemui.yasvara.DepthSubjectView
import com.android.systemui.yasvara.LockLayout
import com.android.systemui.yasvara.LockLayout.Companion.largeClockBias
import com.android.systemui.yasvara.WallpaperParallax
import com.android.systemui.yasvara.WallpaperPlacement
import com.android.systemui.wallpapers.domain.interactor.WallpaperFocalAreaInteractor
import com.android.systemui.window.domain.interactor.WindowRootViewBlurInteractor
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

@AssistedFactory
interface KeyguardPreviewRendererFactory {
    fun create(
        previewViewModel: KeyguardPreviewViewModel,
        clockViewModel: KeyguardPreviewClockViewModel,
        smartspaceViewModel: KeyguardPreviewSmartspaceViewModel,
    ): KeyguardPreviewRenderer
}

/** Renders the preview of the lock screen. */
class KeyguardPreviewRenderer
@AssistedInject
constructor(
    @Application private val context: Context,
    @MainImmediate private val mainDispatcher: CoroutineDispatcher,
    @Main private val mainHandler: Handler,
    @Background private val backgroundDispatcher: CoroutineDispatcher,
    @Assisted private val previewViewModel: KeyguardPreviewViewModel,
    @Assisted private val clockViewModel: KeyguardPreviewClockViewModel,
    @Assisted private val smartspaceViewModel: KeyguardPreviewSmartspaceViewModel,
    private val quickAffordancesCombinedViewModel: KeyguardQuickAffordancesCombinedViewModel,
    displayManager: DisplayManager,
    private val windowManager: WindowManager,
    private val clockController: ClockEventController,
    private val clockRegistry: ClockRegistry,
    private val broadcastDispatcher: BroadcastDispatcher,
    private val lockscreenSmartspaceController: LockscreenSmartspaceController,
    private val udfpsOverlayInteractor: UdfpsOverlayInteractor,
    private val indicationController: KeyguardIndicationController,
    private val secureSettings: SecureSettings,
    private val defaultShortcutsSection: DefaultShortcutsSection,
    private val keyguardQuickAffordanceViewBinder: KeyguardQuickAffordanceViewBinder,
    private val wallpaperFocalAreaInteractor: WallpaperFocalAreaInteractor,
    private val statusBarPreviewBinder: KeyguardStatusBarPreviewBinder,
    private val slicePreviewBinder: KeyguardSlicePreviewBinder,
    private val lockLayout: LockLayout,
    private val depth: DepthRepository,
    private val parallax: WallpaperParallax,
    private val wallpaperPlacement: WallpaperPlacement,
    @Application private val applicationScope: CoroutineScope,
    private val windowRootViewBlurInteractor: WindowRootViewBlurInteractor,
    private val themeManager: ThemeManager?,
) {
    /** A clock placement the host is trying out, or null for the saved one. */
    private val draftClockPlacement = MutableStateFlow<ClockPlacement?>(null)
    /** A live per-element & layer transform drafted by the host, or null for saved. */
    private val draftClockTransform = MutableStateFlow<ClockTransform?>(null)
    /** Live AOD preview draft controls (0 awake .. 1 full AOD). */
    private val draftDozeAmount = MutableStateFlow(0f)
    private val draftAodMode = MutableStateFlow<String?>(null)
    private val draftAodClockFace = MutableStateFlow<String?>(null)
    private val draftAodDateStyle = MutableStateFlow<String?>(null)
    private val draftAodWallpaperPath = MutableStateFlow<String?>(null)

    private var previewStatusBarView: View? = null
    private var previewDepthSubjectView: DepthSubjectView? = null
    private var previewUdfpsContainer: View? = null
    private var previewUdfpsOverlay: com.android.systemui.yasvara.effects.YasUdfpsOverlayView? = null
    private var previewUdfpsLottie: ImageView? = null
    private var previewAodNotifIcons: LinearLayout? = null
    private var aodBackdropContainer: FrameLayout? = null
    private var aodBackdropImage: ImageView? = null
    private var aodBackdropScrim: View? = null
    private var loadedAodWallpaperPath: String? = null
    private var loadedAodWallpaperBitmap: Bitmap? = null
    private var boundsTrigger: (() -> Unit)? = null

    private lateinit var host: SurfaceControlViewHost

    private var _surfacePackage: SurfaceControlViewHost.SurfacePackage? = null
    val surfacePackage: SurfaceControlViewHost.SurfacePackage
        get() = _surfacePackage ?: checkNotNull(host.surfacePackage).also { _surfacePackage = it }

    private var smartSpaceView: View? = null
    private var largeDateView: View? = null
    private var smallDateView: View? = null

    private val disposables = DisposableHandles()
    private var isDestroyed = false

    private val isFullLockScreen: Boolean
        get() = previewViewModel.request.getBoolean(KEY_FULL_LOCK_SCREEN, false)

    private val shortcutsBindings = mutableSetOf<KeyguardQuickAffordanceViewBinder.Binding>()

    @ThemeStyle.Type private var themeStyle: Int? = null

    /**
     * Transaction to send early wakeup requests to SurfaceFlinger so that GPU can be ready for
     * heavy rendering.
     */
    private val transaction = SurfaceControl.Transaction()
    private var isInEarlyWakeUp = false
    /** Token for early wakeup requests to SurfaceFlinger. */
    private val earlyWakeupInfo =
        EarlyWakeupInfo().apply {
            token = Binder()
            trace = TAG
        }

    private val onAttachStateChangeListener =
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (windowRootViewBlurInteractor.isBlurCurrentlySupported.value) {
                    startEarlyWakeup()
                }
            }

            override fun onViewDetachedFromWindow(view: View) {
                if (windowRootViewBlurInteractor.isBlurCurrentlySupported.value) {
                    endEarlyWakeup()
                }
            }
        }

    init {
        clockController.isPreview = true
        clockController.registerListeners()
        disposables += DisposableHandle { clockController.unregisterListeners() }
        clockController.setFallbackWeatherData(WeatherData.getPlaceholderWeatherData())

        quickAffordancesCombinedViewModel.enablePreviewMode(
            initiallySelectedSlotId =
                previewViewModel.request.getString(KEY_INITIALLY_SELECTED_SLOT_ID)
                    ?: KeyguardQuickAffordanceSlots.SLOT_ID_BOTTOM_START,
            shouldHighlightSelectedAffordance = previewViewModel.shouldHighlightSelectedAffordance,
        )

        if (Flags.doNotUseRunBlocking()) {
            mainHandler.post { provideSurfaceControlViewHost(displayManager) }
        } else {
            runBlocking(context = mainDispatcher) { provideSurfaceControlViewHost(displayManager) }
        }
    }

    private fun startEarlyWakeup() {
        if (!isInEarlyWakeUp) {
            transaction.setEarlyWakeupStart(earlyWakeupInfo)
            transaction.apply()
            isInEarlyWakeUp = true
        }
    }

    private fun endEarlyWakeup() {
        if (isInEarlyWakeUp) {
            transaction.setEarlyWakeupEnd(earlyWakeupInfo)
            transaction.apply()
            isInEarlyWakeUp = false
        }
    }

    private fun provideSurfaceControlViewHost(displayManager: DisplayManager) {
        host =
            SurfaceControlViewHost(
                context,
                displayManager.getDisplay(DEFAULT_DISPLAY),
                previewViewModel.hostToken?.let { InputTransferToken(it) },
                TAG,
            )
        disposables += DisposableHandle {
            _surfacePackage?.release()
            _surfacePackage = null
            host.release()
        }
    }

    fun render() {
        mainHandler.post {
            if (isDestroyed) return@post
            val previewContext = previewViewModel.previewContext
            val rootView =
                ConstraintLayout(previewContext).apply {
                    clipChildren = false
                    clipToPadding = false
                }

            setupKeyguardRootView(previewContext, rootView)
            if (isFullLockScreen) {
                setUpStatusBar(previewContext, rootView)
                reportLayout(rootView)
            }

            val displayInfo =
                previewViewModel.display?.let {
                    val displayInfo = DisplayInfo()
                    it.getDisplayInfo(displayInfo)
                    displayInfo
                }

            rootView.measure(
                View.MeasureSpec.makeMeasureSpec(
                    displayInfo?.logicalWidth ?: windowManager.currentWindowMetrics.bounds.width(),
                    View.MeasureSpec.EXACTLY,
                ),
                View.MeasureSpec.makeMeasureSpec(
                    displayInfo?.logicalHeight
                        ?: windowManager.currentWindowMetrics.bounds.height(),
                    View.MeasureSpec.EXACTLY,
                ),
            )
            rootView.layout(0, 0, rootView.measuredWidth, rootView.measuredHeight)

            // This aspect scales the view to fit in the surface and centers it
            val scale: Float =
                (previewViewModel.targetWidth / rootView.measuredWidth.toFloat()).coerceAtMost(
                    previewViewModel.targetHeight / rootView.measuredHeight.toFloat()
                )

            rootView.scaleX = scale
            rootView.scaleY = scale
            rootView.pivotX = 0f
            rootView.pivotY = 0f
            rootView.translationX = (previewViewModel.targetWidth - scale * rootView.width) / 2
            rootView.translationY = (previewViewModel.targetHeight - scale * rootView.height) / 2

            if (isDestroyed) {
                return@post
            }

            host.setView(rootView, rootView.measuredWidth, rootView.measuredHeight)
        }
    }

    fun onStartCustomizingQuickAffordances(initiallySelectedSlotId: String?) {
        quickAffordancesCombinedViewModel.enablePreviewMode(
            initiallySelectedSlotId = initiallySelectedSlotId,
            shouldHighlightSelectedAffordance = true,
        )
    }

    fun onSlotSelected(slotId: String) {
        quickAffordancesCombinedViewModel.onPreviewSlotSelected(slotId = slotId)
    }

    fun onPreviewQuickAffordanceSelected(slotId: String, quickAffordanceId: String) {
        quickAffordancesCombinedViewModel.onPreviewQuickAffordanceSelected(
            slotId,
            quickAffordanceId,
        )
    }

    fun onDefaultPreview() {
        quickAffordancesCombinedViewModel.onClearPreviewQuickAffordances()
        quickAffordancesCombinedViewModel.enablePreviewMode(
            initiallySelectedSlotId = null,
            shouldHighlightSelectedAffordance = false,
        )
    }

    /** Previews the clock at [placement], or at the saved placement when null. */
    fun onClockPlacementDraft(placement: ClockPlacement?) {
        draftClockPlacement.value = placement
    }

    /** Previews the clock with live per-element & layer [transform], or saved when null. */
    fun onClockTransformDraft(transform: ClockTransform?) {
        draftClockTransform.value = transform
        boundsTrigger?.invoke()
    }

    /** Previews continuous AOD doze progress (0 awake .. 1 full AOD). */
    fun onDozeAmountDraft(doze: Float) {
        draftDozeAmount.value = doze.coerceIn(0f, 1f)
    }

    /** Previews AOD display mode ("partial", "depth_oled", "fullscreen", "custom"). */
    fun onAodModeDraft(mode: String?) {
        draftAodMode.value = mode
    }

    /** Previews an optional secondary AOD clock face ID ("same" or blank uses lock clock). */
    fun onAodClockFaceDraft(clockFace: String?) {
        draftAodClockFace.value = clockFace
    }

    /** Previews an optional AOD date style ("same", "stock", "full", "pill", "stacked", "slash", "mono", "hidden"). */
    fun onAodDateStyleDraft(dateStyle: String?) {
        draftAodDateStyle.value = dateStyle
    }

    /** Previews a custom AOD wallpaper image file/URI path for "custom" AOD mode. */
    fun onAodWallpaperPathDraft(path: String?) {
        draftAodWallpaperPath.value = path
    }

    /** Clears all live AOD preview drafts back to awake/saved defaults. */
    fun onClearAodDrafts() {
        draftDozeAmount.value = 0f
        draftAodMode.value = null
        draftAodClockFace.value = null
        draftAodDateStyle.value = null
        draftAodWallpaperPath.value = null
    }

    /** Restyles the clock shown, for a draft that changes only its axes. */
    fun onClockAxesDraft(axes: ClockAxisStyle) {
        mainHandler.post {
            clockController.clock?.let {
                it.largeClock.animations.onFontAxesChanged(axes)
                it.smallClock.animations.onFontAxesChanged(axes)
            }
        }
    }

    fun onClockSizeSelected(clockSize: ClockSizeSetting) {
        when (clockSize) {
            ClockSizeSetting.DYNAMIC,
            ClockSizeSetting.LARGE -> {
                if (clockViewModel.shouldSmallDateWeatherBeBelowLargeClock()) {
                    largeDateView?.post {
                        smallDateView?.visibility = View.GONE
                        largeDateView?.visibility = View.VISIBLE
                    }
                } else {
                    largeDateView?.post {
                        smallDateView?.visibility = View.VISIBLE
                        largeDateView?.visibility = View.GONE
                    }
                }
            }

            ClockSizeSetting.SMALL -> {
                largeDateView?.post {
                    smallDateView?.visibility = View.VISIBLE
                    largeDateView?.visibility = View.GONE
                }
            }
        }
        smartSpaceView?.post { smartSpaceView?.visibility = View.GONE }
    }

    fun destroy() {
        isDestroyed = true
        val cleanup = {
            previewUdfpsOverlay?.setPreviewLoop(false)
            aodBackdropImage?.setImageDrawable(null)
            loadedAodWallpaperBitmap = null
            loadedAodWallpaperPath = null
            previewUdfpsOverlay = null
            previewUdfpsContainer = null
            previewUdfpsLottie = null
            previewDepthSubjectView = null
            previewStatusBarView = null
            previewAodNotifIcons = null
            aodBackdropContainer = null
            aodBackdropImage = null
            aodBackdropScrim = null
            boundsTrigger = null
            lockscreenSmartspaceController.disconnect()
            disposables.dispose()
            shortcutsBindings.forEach { it.destroy() }
        }
        if (android.os.Looper.myLooper() == mainHandler.looper) {
            cleanup()
        } else {
            mainHandler.post(cleanup)
        }
    }

    /**
     * Hides or shows smartspace
     *
     * @param hide TRUE hides smartspace, FALSE shows smartspace
     */
    fun hideSmartspace(hide: Boolean) {
        mainHandler.post {
            smartSpaceView?.visibility = if (hide) View.INVISIBLE else View.VISIBLE
            clockViewModel.setShowClock(!hide)
        }
    }

    /**
     * This sets up and shows a non-interactive smart space
     *
     * The top padding is as follows: Status bar height + clock top margin + keyguard smart space
     * top offset
     *
     * The start padding is as follows: Clock padding start + Below clock padding start
     *
     * The end padding is as follows: Below clock padding end
     */
    private fun setUpSmartspace(previewContext: Context, parentView: ConstraintLayout) {
        if (!lockscreenSmartspaceController.isEnabled) {
            return
        }

        if (smartSpaceView != null) {
            parentView.removeView(smartSpaceView)
        }

        val cs = ConstraintSet()
        cs.clone(parentView)
        cs.apply {
            largeDateView =
                lockscreenSmartspaceController.buildAndConnectDateView(previewContext, true)

            smallDateView =
                lockscreenSmartspaceController.buildAndConnectDateView(previewContext, false)
            parentView.addView(largeDateView)
            parentView.addView(smallDateView)
        }
        cs.applyTo(parentView)
    }

    private fun setupKeyguardRootView(previewContext: Context, rootView: ConstraintLayout) {
        val keyguardRootView = KeyguardRootView(previewContext, null)
        rootView.addView(
            keyguardRootView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        setUpAodBackdrop(previewContext, keyguardRootView)
        setUpUdfps(previewContext, keyguardRootView)
        setUpChargingIndicator(previewContext, keyguardRootView)
        setUpDepthSubject(previewContext, keyguardRootView)

        setupShortcuts(keyguardRootView)

        if (!clockViewModel.shouldHideClock) {
            setUpClock(previewContext, rootView)
            setUpSmartspace(previewContext, keyguardRootView)
            if (isFullLockScreen) {
                slicePreviewBinder.bind(previewContext, keyguardRootView)?.let { disposables += it }
            }
            KeyguardPreviewSmartspaceViewBinder.bind(
                keyguardRootView,
                smartspaceViewModel,
                previewViewModel,
            )
            KeyguardPreviewClockViewBinder.bind(
                keyguardRootView,
                clockViewModel,
                clockRegistry,
                ::updateClockAppearance,
                previewViewModel.buildPreviewConfig(),
                combine(lockLayout.clockPlacement, draftClockPlacement) { saved, draft ->
                    (draft ?: saved).largeClockBias()
                },
                combine(lockLayout.clockTransform, draftClockTransform, draftDozeAmount) {
                    saved,
                    draft,
                    doze ->
                    (draft ?: saved).interpolatedForDoze(doze)
                },
                draftAodDateStyle,
                onTransformApplied = { boundsTrigger?.invoke() },
            )
        }
        setUpAodNotificationIcons(previewContext, keyguardRootView)
        bindAodPreviewState(previewContext, keyguardRootView)
    }

    /**
     * Live monochrome AOD notification app icon row matching real AOD's
     * [R.id.aod_notification_icon_container], driven by doze progress, AOD showNotifications
     * toggle, AOD accent color, and notification layer transforms.
     */
    private fun setUpAodNotificationIcons(previewContext: Context, parentView: ConstraintLayout) {
        val density = previewContext.resources.displayMetrics.density
        val iconPx = (20f * density).toInt().coerceAtLeast(1)
        val gapPx = (14f * density).toInt().coerceAtLeast(1)
        val padPx = (4f * density).toInt().coerceAtLeast(1)
        val rowId = R.id.aod_notification_icon_container
        val row =
            LinearLayout(previewContext).apply {
                id = rowId
                tag = "yas_notifications"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(padPx, padPx, padPx, padPx)
                visibility = View.GONE
                alpha = 0f
                isClickable = false
                isFocusable = false
            }
        val sampleDrawables =
            intArrayOf(
                R.drawable.ic_message,
                R.drawable.ic_notification_bell,
                R.drawable.ic_alarm,
            )
        sampleDrawables.forEachIndexed { idx, resId ->
            val iv =
                ImageView(previewContext).apply {
                    setImageResource(resId)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
                }
            val lp =
                LinearLayout.LayoutParams(iconPx, iconPx).apply {
                    if (idx < sampleDrawables.lastIndex) {
                        marginEnd = gapPx
                    }
                }
            row.addView(iv, lp)
        }
        previewAodNotifIcons = row
        parentView.addView(row)

        val topMargin = (12f * density).toInt()
        val sliceAnchor = parentView.findViewById<View>(R.id.keyguard_slice_view)
        val dateAnchor = smallDateView?.takeIf { it.parent === parentView }

        ConstraintSet().apply {
            clone(parentView)
            constrainWidth(rowId, ConstraintSet.WRAP_CONTENT)
            constrainHeight(rowId, ConstraintSet.WRAP_CONTENT)
            connect(rowId, START, PARENT_ID, START)
            connect(rowId, ConstraintSet.END, PARENT_ID, ConstraintSet.END)
            when {
                sliceAnchor != null ->
                    connect(rowId, TOP, R.id.keyguard_slice_view, ConstraintSet.BOTTOM, topMargin)
                dateAnchor != null ->
                    connect(rowId, TOP, dateAnchor.id, ConstraintSet.BOTTOM, topMargin)
                else ->
                    connect(rowId, TOP, PARENT_ID, TOP, (230f * density).toInt())
            }
            applyTo(parentView)
        }
    }

    /**
     * Adds an AOD backdrop layer behind all lock screen elements (always painted furthest back by
     * [KeyguardRootView]) supporting `"partial"`, `"depth_oled"`, `"fullscreen"`, and `"custom"`.
     */
    private fun setUpAodBackdrop(previewContext: Context, parentView: KeyguardRootView) {
        val img =
            ImageView(previewContext).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                visibility = View.GONE
            }
        val scrim =
            View(previewContext).apply {
                setBackgroundColor(Color.BLACK)
            }
        val backdropId = View.generateViewId()
        val container =
            FrameLayout(previewContext).apply {
                id = backdropId
                tag = "yas_aod_backdrop"
                visibility = View.GONE
                alpha = 0f
                isClickable = false
                isFocusable = false
                addView(
                    img,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
                addView(
                    scrim,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
        aodBackdropImage = img
        aodBackdropScrim = scrim
        aodBackdropContainer = container
        parentView.addView(
            container,
            0,
            ConstraintLayout.LayoutParams(
                ConstraintLayout.LayoutParams.MATCH_PARENT,
                ConstraintLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        ConstraintSet().apply {
            clone(parentView)
            constrainWidth(backdropId, ConstraintSet.MATCH_CONSTRAINT)
            constrainHeight(backdropId, ConstraintSet.MATCH_CONSTRAINT)
            connect(backdropId, ConstraintSet.START, PARENT_ID, ConstraintSet.START)
            connect(backdropId, ConstraintSet.END, PARENT_ID, ConstraintSet.END)
            connect(backdropId, ConstraintSet.TOP, PARENT_ID, ConstraintSet.TOP)
            connect(backdropId, ConstraintSet.BOTTOM, PARENT_ID, ConstraintSet.BOTTOM)
            applyTo(parentView)
        }
    }

    private fun bindAodPreviewState(previewContext: Context, keyguardRootView: KeyguardRootView) {
        val aodDraftFlow =
            combine(
                draftDozeAmount,
                draftAodMode,
                draftAodClockFace,
                draftAodDateStyle,
                draftAodWallpaperPath,
                ::AodDraftState,
            )
        disposables +=
            keyguardRootView.repeatWhenAttached {
                lifecycleScope.launch {
                    combine(
                            aodDraftFlow,
                            com.android.systemui.yasvara.effects.YasSystemEffectsPolicy.aod,
                            combine(lockLayout.clockTransform, draftClockTransform) { s, d -> d ?: s },
                        ) { draft, savedAod, transform ->
                            Triple(draft, savedAod, transform)
                        }
                        .collect { (draft, savedAod, transform) ->
                            val doze = draft.doze.coerceIn(0f, 1f)
                            val mode =
                                draft.mode?.takeIf { it.isNotBlank() }
                                    ?: savedAod.effectiveWallpaperMode
                            val effectiveAodClockFace =
                                draft.clockFace?.takeIf { it.isNotBlank() } ?: savedAod.clockFace
                            val effectiveAodDateStyle =
                                draft.dateStyle?.takeIf { it.isNotBlank() }
                                    ?: savedAod.dateStyle.takeIf { it.isNotBlank() && it != "same" }
                                    ?: transform.aodDateStyle

                            // 1. AOD backdrop overlay (solid OLED black, 76% scrim, or custom wallpaper)
                            val effectiveWallPath =
                                draft.wallpaperPath?.takeIf { it.isNotBlank() } ?: savedAod.wallpaperPath
                            updateAodBackdrop(previewContext, doze, mode, effectiveWallPath)

                            // 2. Depth subject visibility in depth_oled and fullscreen AOD modes
                            previewDepthSubjectView?.aodModeOverride = mode
                            previewDepthSubjectView?.dozeAmount = doze

                            // 3. Drive active clock doze + secondary AOD clock face & morph live!
                            clockController.setPreviewDozeAmount(doze)
                            applyAodClockFaceOverride(
                                clock = clockController.clock,
                                clockFace = effectiveAodClockFace,
                                morph = savedAod.clockMorph,
                            )

                            // 4. Drive KeyguardSliceView doze, AOD date style morph & custom colors
                            keyguardRootView
                                .findViewById<KeyguardSliceView>(R.id.keyguard_slice_view)
                                ?.let { sliceView ->
                                    sliceView.setYasDateColor(transform.dateColor)
                                    sliceView.setYasAodColor(savedAod.accentColor)
                                    sliceView.setYasAodDateStyle(effectiveAodDateStyle)
                                    sliceView.setDarkAmount(doze)
                                }

                            // 5. UDFPS AOD state & custom color override
                            previewUdfpsOverlay?.customColorOverride = transform.udfpsColor
                            previewUdfpsOverlay?.setFingerprintState(
                                isFingerprint = true,
                                isAod = doze >= 0.5f,
                            )
                            previewUdfpsContainer?.background?.mutate()?.alpha =
                                ((1f - doze) * 255f).roundToInt().coerceIn(0, 255)
                            previewUdfpsLottie?.let { fp ->
                                when {
                                    transform.udfpsColor != 0 -> fp.setColorFilter(transform.udfpsColor)
                                    doze >= 0.5f -> fp.setColorFilter(Color.WHITE)
                                    else -> fp.clearColorFilter()
                                }
                            }

                            // 6. Status bar (also respects "status_bar" hide toggle!) & shortcuts
                            val awakeAlpha = (1f - doze).coerceIn(0f, 1f)
                            val hideSb = "status_bar" in transform.hiddenLayers
                            previewStatusBarView?.alpha = if (hideSb) 0f else awakeAlpha
                            previewStatusBarView?.visibility = if (hideSb) View.INVISIBLE else View.VISIBLE
                            keyguardRootView.findViewById<View>(R.id.start_button)?.alpha = awakeAlpha
                            keyguardRootView.findViewById<View>(R.id.end_button)?.alpha = awakeAlpha

                            // 6b. Live monochrome AOD notification app icon row
                            previewAodNotifIcons?.let { row ->
                                val allowAodNotifs =
                                    savedAod.showNotifications &&
                                        "notifications" !in transform.hiddenLayers
                                val iconFade = ((doze - 0.35f) / 0.65f).coerceIn(0f, 1f)
                                val targetAlpha = if (allowAodNotifs) iconFade else 0f
                                row.alpha = targetAlpha
                                row.visibility = if (targetAlpha > 0.01f) View.VISIBLE else View.GONE
                                val iconTint =
                                    if (savedAod.accentColor != 0) savedAod.accentColor else Color.WHITE
                                for (i in 0 until row.childCount) {
                                    (row.getChildAt(i) as? ImageView)?.setColorFilter(
                                        iconTint,
                                        PorterDuff.Mode.SRC_IN,
                                    )
                                }
                                LockLayout.applyAodNotifTransform(row, transform)
                            }

                            // 7. Sync multi-photo stickers with live AOD doze cross-fade
                            LockLayout.syncStickers(
                                root = keyguardRootView,
                                transform = transform,
                                dozeAmount = doze,
                                onBoundsReady = { boundsTrigger?.invoke() },
                            )
                            boundsTrigger?.invoke()
                        }
                }
            }
    }

    private fun applyAodClockFaceOverride(
        clock: ClockController?,
        clockFace: String?,
        morph: String? = null,
    ) {
        if (clock == null) return
        (clock.largeClock.layout.views + clock.smallClock.layout.views).forEach { v ->
            if (v is org.yasvara.clocks.ClockFaceView) {
                v.aodClockFaceOverride = clockFace
                if (!morph.isNullOrBlank()) v.aodMorphOverride = morph
                v.invalidate()
            }
        }
    }

    private fun updateAodBackdrop(
        previewContext: Context,
        doze: Float,
        mode: String,
        wallpaperPath: String?,
    ) {
        val container = aodBackdropContainer ?: return
        val image = aodBackdropImage ?: return
        val scrim = aodBackdropScrim ?: return
        if (doze <= 0.001f) {
            container.visibility = View.GONE
            container.alpha = 0f
            return
        }
        container.visibility = View.VISIBLE
        container.alpha = doze
        when (mode) {
            "fullscreen" -> {
                image.visibility = View.GONE
                scrim.setBackgroundColor(Color.argb(194, 0, 0, 0))
            }
            "custom" -> {
                val normalizedPath = wallpaperPath?.let { DepthSubjectView.normalizeStudioMediaUri(it) }
                if (normalizedPath.isNullOrBlank()) {
                    image.visibility = View.GONE
                    scrim.setBackgroundColor(Color.BLACK)
                } else if (normalizedPath == loadedAodWallpaperPath) {
                    val bmp = loadedAodWallpaperBitmap
                    if (bmp != null && !bmp.isRecycled) {
                        image.setImageBitmap(bmp)
                        image.visibility = View.VISIBLE
                        scrim.setBackgroundColor(Color.argb(140, 0, 0, 0))
                    } else {
                        image.visibility = View.GONE
                        scrim.setBackgroundColor(Color.BLACK)
                    }
                } else {
                    loadedAodWallpaperPath = normalizedPath
                    scrim.setBackgroundColor(Color.BLACK)
                    applicationScope.launch(backgroundDispatcher) {
                        val decoded = decodeAodWallpaperSampled(previewContext, normalizedPath)
                        withContext(mainDispatcher) {
                            if (isDestroyed || loadedAodWallpaperPath != normalizedPath) return@withContext
                            loadedAodWallpaperBitmap = decoded
                            if (decoded != null) {
                                image.setImageBitmap(decoded)
                                image.visibility = View.VISIBLE
                                scrim.setBackgroundColor(Color.argb(140, 0, 0, 0))
                            } else {
                                // Allow retry on subsequent updates instead of sticking black forever.
                                loadedAodWallpaperPath = null
                                image.visibility = View.GONE
                                scrim.setBackgroundColor(Color.BLACK)
                            }
                        }
                    }
                }
            }
            else -> {
                // "partial" and "depth_oled": pure OLED black backdrop behind subject & clock
                image.visibility = View.GONE
                scrim.setBackgroundColor(Color.BLACK)
            }
        }
    }

    private fun decodeAodWallpaperSampled(previewContext: Context, path: String): Bitmap? =
        runCatching {
            val normalized = DepthSubjectView.normalizeStudioMediaUri(path)
            val reqW = previewViewModel.targetWidth.coerceAtLeast(540)
            val reqH = previewViewModel.targetHeight.coerceAtLeast(960)
            val isUri = normalized.startsWith("content://") || normalized.startsWith("file://")
            val resolver = context.contentResolver
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (isUri) {
                resolver.openInputStream(Uri.parse(normalized))?.use {
                    BitmapFactory.decodeStream(it, null, boundsOpts)
                }
            } else {
                val f = File(normalized)
                if (!f.exists() || !f.canRead()) return@runCatching null
                BitmapFactory.decodeFile(f.absolutePath, boundsOpts)
            }
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return@runCatching null
            var sample = 1
            while (
                boundsOpts.outWidth / (sample * 2) >= reqW &&
                    boundsOpts.outHeight / (sample * 2) >= reqH
            ) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            if (isUri) {
                resolver.openInputStream(Uri.parse(normalized))?.use {
                    BitmapFactory.decodeStream(it, null, decodeOpts)
                }
            } else {
                BitmapFactory.decodeFile(normalized, decodeOpts)
            }
        }.onFailure {
            Log.w(TAG, "Failed to decode custom AOD wallpaper: $path", it)
        }.getOrNull()

    /** Adds the depth wallpaper's subject, drawn as on the lock screen but without motion. */
    private fun setUpDepthSubject(previewContext: Context, parentView: ConstraintLayout) {
        val view = DepthSubjectView(previewContext, parallax, wallpaperPlacement).apply {
            id = DepthSubjectView.VIEW_ID
            live = false
            subject = depth.subject.value
            config = depth.config.value
            dozeAmount = draftDozeAmount.value
            aodModeOverride = draftAodMode.value
        }
        previewDepthSubjectView = view
        parentView.addView(
            view,
            ConstraintLayout.LayoutParams(
                ConstraintLayout.LayoutParams.MATCH_PARENT,
                ConstraintLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        ConstraintSet().apply {
            clone(parentView)
            constrainWidth(DepthSubjectView.VIEW_ID, ConstraintSet.MATCH_CONSTRAINT)
            constrainHeight(DepthSubjectView.VIEW_ID, ConstraintSet.MATCH_CONSTRAINT)
            connect(DepthSubjectView.VIEW_ID, ConstraintSet.START, PARENT_ID, ConstraintSet.START)
            connect(DepthSubjectView.VIEW_ID, ConstraintSet.END, PARENT_ID, ConstraintSet.END)
            connect(DepthSubjectView.VIEW_ID, ConstraintSet.TOP, PARENT_ID, ConstraintSet.TOP)
            connect(DepthSubjectView.VIEW_ID, ConstraintSet.BOTTOM, PARENT_ID, ConstraintSet.BOTTOM)
            applyTo(parentView)
        }
        val job = applicationScope.launch {
            launch { depth.subject.collect { view.subject = it } }
            launch { depth.config.collect { view.config = it } }
        }
        disposables += DisposableHandle { job.cancel() }
    }

    /** Adds the real lock screen status bar, for hosts that preview the whole screen. */
    private fun setUpStatusBar(previewContext: Context, rootView: ConstraintLayout) {
        // The battery is drawn with Compose, which needs a lifecycle on the window root.
        rootView.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    ComposeInitializer.onAttachedToWindow(v)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    ComposeInitializer.onDetachedFromWindow(v)
                }
            }
        )
        val beforeCount = rootView.childCount
        disposables += statusBarPreviewBinder.bind(previewContext, rootView)
        if (rootView.childCount > beforeCount) {
            previewStatusBarView =
                rootView.getChildAt(rootView.childCount - 1).also { sb ->
                    sb.alpha = (1f - draftDozeAmount.value).coerceIn(0f, 1f)
                }
        }
    }

    /**
     * Tells the host where lock screen elements & notifications sit, using tight matrix-mapped
     * bounds (incorporating scale, rotation, pivot, and translation) in [rootView] coordinates.
     */
    private fun reportLayout(rootView: ViewGroup) {
        val host =
            previewViewModel.request.getParcelable(KEY_HOST_CALLBACK, Messenger::class.java)
                ?: return
        val margin =
            context.resources.getDimensionPixelSize(R.dimen.keyguard_status_view_bottom_margin)
        val bounds = Rect()
        var reportedTop = -1
        val reportedClock = Rect()
        val reportedDate = Rect()
        val reportedUdfps = Rect()
        val reportedCharge = Rect()
        val reportedStart = Rect()
        val reportedEnd = Rect()
        val reportedAodNotif = Rect()

        fun viewRectInRoot(v: View?): Rect {
            if (v == null || !v.isShown || v.width <= 0 || v.height <= 0 || v.parent == null) {
                return Rect()
            }
            return mappedRectInRoot(v, RectF(0f, 0f, v.width.toFloat(), v.height.toFloat()), rootView)
        }

        fun tightDateRectInRoot(): Rect {
            val sliceView = rootView.findViewById<KeyguardSliceView>(R.id.keyguard_slice_view)
            if (sliceView != null && sliceView.isShown && sliceView.width > 0 && sliceView.height > 0) {
                val content = sliceView.computeVisibleContentBoundsLocal()
                if (!content.isEmpty) {
                    return mappedRectInRoot(sliceView, content, rootView)
                }
            }
            return viewRectInRoot(smallDateView)
        }

        fun tightChargeRectInRoot(): Rect {
            val area = rootView.findViewById<View>(R.id.keyguard_indication_area) ?: return Rect()
            if (!area.isShown || area.width <= 0 || area.height <= 0) return Rect()
            val textView: TextView? =
                if (area is TextView) area
                else if (area is ViewGroup) {
                    (0 until area.childCount)
                        .map { area.getChildAt(it) }
                        .filterIsInstance<TextView>()
                        .firstOrNull { it.isShown && !it.text.isNullOrBlank() && it.width > 0 }
                } else null
            if (textView != null && textView.height > 0) {
                val layout = textView.layout
                val textW =
                    if (layout != null && layout.lineCount > 0) {
                        var maxW = 0f
                        for (i in 0 until layout.lineCount) {
                            val lw = layout.getLineWidth(i)
                            if (lw > maxW) maxW = lw
                        }
                        maxW
                    } else {
                        textView.paint.measureText(textView.text?.toString().orEmpty())
                    }
                val contentW =
                    (textW + textView.compoundPaddingLeft + textView.compoundPaddingRight)
                        .coerceIn(1f, textView.width.toFloat())
                val horizGravity =
                    Gravity.getAbsoluteGravity(textView.gravity, textView.layoutDirection) and
                        Gravity.HORIZONTAL_GRAVITY_MASK
                val left =
                    when (horizGravity) {
                        Gravity.CENTER_HORIZONTAL -> ((textView.width - contentW) * 0.5f).coerceAtLeast(0f)
                        Gravity.RIGHT -> (textView.width - contentW).coerceAtLeast(0f)
                        else -> 0f
                    }
                return mappedRectInRoot(
                    textView,
                    RectF(left, 0f, left + contentW, textView.height.toFloat()),
                    rootView,
                )
            }
            return viewRectInRoot(area)
        }

        var reportedStickers: Map<String, Rect> = emptyMap()

        fun emitBoundsIfChanged() {
            if (isDestroyed) return
            val clock = visibleClockBounds(rootView)
            val dateView =
                rootView.findViewById<View>(R.id.keyguard_slice_view)
                    ?: smallDateView
            val dateRect = tightDateRectInRoot()
            val udfpsRect =
                viewRectInRoot(rootView.findViewById(KeyguardPreviewClockViewBinder.lockViewId))
                    .takeIf { !it.isEmpty }
                    ?: Rect(udfpsOverlayInteractor.udfpsOverlayParams.value.sensorBounds)
            val chargeRect = tightChargeRectInRoot()
            val startRect = viewRectInRoot(rootView.findViewById(R.id.start_button))
            val endRect = viewRectInRoot(rootView.findViewById(R.id.end_button))
            val aodNotifRect =
                viewRectInRoot(rootView.findViewById(R.id.aod_notification_icon_container))
            val stickerRects = buildMap<String, Rect> {
                for (i in 0 until rootView.childCount) {
                    val child = rootView.getChildAt(i)
                    val tag = child.tag as? String ?: continue
                    if (!tag.startsWith("yas_sticker:")) continue
                    val rect = viewRectInRoot(child)
                    if (!rect.isEmpty) {
                        put(tag.removePrefix("yas_"), rect)
                    }
                }
            }

            if (
                clock != reportedClock ||
                    dateRect != reportedDate ||
                    udfpsRect != reportedUdfps ||
                    chargeRect != reportedCharge ||
                    startRect != reportedStart ||
                    endRect != reportedEnd ||
                    aodNotifRect != reportedAodNotif ||
                    stickerRects != reportedStickers
            ) {
                reportedClock.set(clock)
                reportedDate.set(dateRect)
                reportedUdfps.set(udfpsRect)
                reportedCharge.set(chargeRect)
                reportedStart.set(startRect)
                reportedEnd.set(endRect)
                reportedAodNotif.set(aodNotifRect)
                reportedStickers = stickerRects
                val elements =
                    Bundle().apply {
                        putParcelable(YAS_ELEMENT_CLOCK, Rect(clock))
                        if (!dateRect.isEmpty) putParcelable(YAS_ELEMENT_DATE, Rect(dateRect))
                        if (!udfpsRect.isEmpty) putParcelable(YAS_ELEMENT_UDFPS, Rect(udfpsRect))
                        if (!chargeRect.isEmpty) putParcelable(YAS_ELEMENT_CHARGING, Rect(chargeRect))
                        if (!startRect.isEmpty) putParcelable(YAS_ELEMENT_START_SHORTCUT, Rect(startRect))
                        if (!endRect.isEmpty) putParcelable(YAS_ELEMENT_END_SHORTCUT, Rect(endRect))
                        if (!aodNotifRect.isEmpty) {
                            putParcelable(YAS_ELEMENT_AOD_NOTIFS, Rect(aodNotifRect))
                        }
                        for ((layerId, rect) in stickerRects) {
                            putParcelable(layerId, Rect(rect))
                        }
                    }
                send(host, MESSAGE_ID_YAS_BOUNDS, Bundle().apply {
                    putBundle(KEY_YAS_BOUNDS, elements)
                })
            }
            val date = dateView ?: return
            date.getDrawingRect(bounds)
            rootView.offsetDescendantRectToMyCoords(date, bounds)
            val top = bounds.bottom + margin
            if (top == reportedTop) return
            reportedTop = top
            send(host, MESSAGE_ID_LAYOUT, Bundle().apply { putInt(KEY_NOTIFICATION_TOP, top) })
        }

        boundsTrigger = {
            if (!isDestroyed) {
                rootView.post { emitBoundsIfChanged() }
            }
        }
        val listener = ViewTreeObserver.OnGlobalLayoutListener { emitBoundsIfChanged() }
        rootView.viewTreeObserver.addOnGlobalLayoutListener(listener)
        disposables += DisposableHandle {
            boundsTrigger = null
            rootView.viewTreeObserver.removeOnGlobalLayoutListener(listener)
        }
    }

    /**
     * Maps [localRect] from [v]'s local coordinates into [rootView] as an UNROTATED scaled rect
     * centered at the view's true visual screen center. This prevents inflating into a large
     * axis-aligned bounding box (AABB) when [v] is rotated, so Laras's rotated selection frame
     * aligns pixel-exact with the element at any angle (`-180°..+180°`).
     */
    private fun mappedRectInRoot(v: View, localRect: RectF, rootView: ViewGroup): Rect {
        if (!v.isShown || v.width <= 0 || v.height <= 0 || v.parent == null) return Rect()
        val pt = floatArrayOf(localRect.centerX(), localRect.centerY())
        var totalScaleX = 1f
        var totalScaleY = 1f
        var cur: View? = v
        while (cur != null && cur !== rootView) {
            cur.matrix.mapPoints(pt)
            totalScaleX *= kotlin.math.abs(cur.scaleX)
            totalScaleY *= kotlin.math.abs(cur.scaleY)
            val parentView = cur.parent as? View
            val scrollX = parentView?.scrollX ?: 0
            val scrollY = parentView?.scrollY ?: 0
            pt[0] += (cur.left - scrollX).toFloat()
            pt[1] += (cur.top - scrollY).toFloat()
            cur = parentView
        }
        if (cur !== rootView) return Rect()
        val halfW = localRect.width() * totalScaleX * 0.5f
        val halfH = localRect.height() * totalScaleY * 0.5f
        return Rect(
            (pt[0] - halfW).roundToInt(),
            (pt[1] - halfH).roundToInt(),
            (pt[0] + halfW).roundToInt(),
            (pt[1] + halfH).roundToInt(),
        )
    }

    private fun send(host: Messenger, what: Int, data: Bundle) {
        try {
            host.send(Message.obtain(null, what).also { it.data = data })
        } catch (e: RemoteException) {
            Log.w(TAG, "Preview host went away", e)
        }
    }

    private fun isEffectivelyVisible(v: View, rootView: ViewGroup): Boolean {
        var cur: View? = v
        while (cur != null && cur !== rootView) {
            if (cur.visibility != View.VISIBLE || cur.alpha <= 0.05f) return false
            cur = cur.parent as? View
        }
        return cur === rootView
    }

    private fun tightClockLocalBounds(v: View, out: RectF): Boolean {
        if (v is org.yasvara.clocks.ClockFaceView && v.visualBoundsLocal(out)) return true
        if (
            v is com.android.systemui.customization.clocks.view.DigitalClockTextView &&
                v.visualBoundsLocal(out)
        ) {
            return true
        }
        if (v is ViewGroup && v.childCount > 0) {
            val childLocal = RectF()
            var hasAny = false
            out.setEmpty()
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.visibility != View.VISIBLE || c.alpha <= 0.05f || c.width <= 0 || c.height <= 0) {
                    continue
                }
                if (!tightClockLocalBounds(c, childLocal)) {
                    childLocal.set(0f, 0f, c.width.toFloat(), c.height.toFloat())
                }
                childLocal.offset(c.left + c.translationX, c.top + c.translationY)
                if (!hasAny) {
                    out.set(childLocal)
                    hasAny = true
                } else {
                    out.union(childLocal)
                }
            }
            if (hasAny && !out.isEmpty) return true
        }
        if (v.width > 0 && v.height > 0) {
            out.set(0f, 0f, v.width.toFloat(), v.height.toFloat())
            return true
        }
        return false
    }

    /** The matrix-mapped tight area the shown clock face covers in [rootView], empty while hidden. */
    private fun visibleClockBounds(rootView: ViewGroup): Rect {
        val clock = clockController.clock ?: return Rect()
        val largeVisible =
            clock.largeClock.layout.views.filter {
                it.width > 0 && it.height > 0 && isEffectivelyVisible(it, rootView)
            }
        val smallVisible =
            clock.smallClock.layout.views.filter {
                it.width > 0 && it.height > 0 && isEffectivelyVisible(it, rootView)
            }
        // Never union crossfading/hidden large + small clocks; pick the active clock phase
        val activeViews =
            when {
                largeVisible.isNotEmpty() && smallVisible.isEmpty() -> largeVisible
                smallVisible.isNotEmpty() && largeVisible.isEmpty() -> smallVisible
                largeVisible.isNotEmpty() && smallVisible.isNotEmpty() -> {
                    val largeAlpha = largeVisible.maxOf { it.alpha }
                    val smallAlpha = smallVisible.maxOf { it.alpha }
                    if (largeAlpha >= smallAlpha) largeVisible else smallVisible
                }
                else -> return Rect()
            }
        val union = Rect()
        val localRect = RectF()
        activeViews.forEach { v ->
            if (tightClockLocalBounds(v, localRect)) {
                val mapped = mappedRectInRoot(v, localRect, rootView)
                if (!mapped.isEmpty) {
                    union.union(mapped)
                }
            }
        }
        return union
    }

    private fun setupShortcuts(keyguardRootView: ConstraintLayout) {
        // Add shortcuts
        val cs = ConstraintSet()
        cs.clone(keyguardRootView)
        defaultShortcutsSection.addViews(keyguardRootView)
        defaultShortcutsSection.applyConstraints(cs)
        cs.applyTo(keyguardRootView)

        val shortcutAlphaFlow = draftDozeAmount.map { (1f - it).coerceIn(0f, 1f) }
        keyguardRootView.findViewById<LaunchableImageView?>(R.id.start_button)?.let { imageView ->
            shortcutsBindings.add(
                keyguardQuickAffordanceViewBinder.bind(
                    view = imageView,
                    viewModel = quickAffordancesCombinedViewModel.startButton,
                    alpha = shortcutAlphaFlow,
                ) { message ->
                    indicationController.showTransientIndication(message)
                }
            )
        }

        keyguardRootView.findViewById<LaunchableImageView?>(R.id.end_button)?.let { imageView ->
            shortcutsBindings.add(
                keyguardQuickAffordanceViewBinder.bind(
                    view = imageView,
                    viewModel = quickAffordancesCombinedViewModel.endButton,
                    alpha = shortcutAlphaFlow,
                ) { message ->
                    indicationController.showTransientIndication(message)
                }
            )
        }
    }

    private fun setUpUdfps(previewContext: Context, parentView: ViewGroup) {
        val sensorBounds = udfpsOverlayInteractor.udfpsOverlayParams.value.sensorBounds

        // If sensorBounds are default rect, then there is no UDFPS
        if (sensorBounds == Rect()) {
            return
        }

        val finger =
            LayoutInflater.from(previewContext)
                .inflate(R.layout.udfps_keyguard_preview, parentView, false) as View

        // Place the UDFPS view in the proper sensor location and attach live YasUdfpsOverlayView
        // so the Lock Screen preview renders the exact 1:1 sensor geometry, icon style & animation.
        val lockViewId = KeyguardPreviewClockViewBinder.lockViewId
        finger.id = lockViewId
        finger.tag = "yas_udfps"
        previewUdfpsContainer = finger
        parentView.clipChildren = false
        parentView.clipToPadding = false
        if (finger is ViewGroup) {
            finger.clipChildren = false
            finger.clipToPadding = false
            val yasOverlay =
                com.android.systemui.yasvara.effects.YasUdfpsOverlayView(previewContext).apply {
                    setFingerprintState(isFingerprint = true, isAod = draftDozeAmount.value >= 0.5f)
                    setPreviewLoop(true)
                }
            previewUdfpsOverlay = yasOverlay
            val overlayPx = (240f * previewContext.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            val overlayLp: ViewGroup.LayoutParams =
                if (finger is ConstraintLayout) {
                    ConstraintLayout.LayoutParams(overlayPx, overlayPx).apply {
                        startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                        endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                        topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                        bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                    }
                } else {
                    FrameLayout.LayoutParams(
                        overlayPx,
                        overlayPx,
                        Gravity.CENTER,
                    )
                }
            finger.addView(yasOverlay, overlayLp)
            // Hide stock fingerprint glyph whenever a custom interior artwork or uploaded PNG is active
            val fpLottie =
                (0 until finger.childCount)
                    .map { finger.getChildAt(it) }
                    .firstOrNull { it is ImageView } as? ImageView
            previewUdfpsLottie = fpLottie
            if (fpLottie != null) {
                disposables +=
                    finger.repeatWhenAttached {
                        lifecycleScope.launch {
                            com.android.systemui.yasvara.effects.YasSystemEffectsPolicy.udfps.collect { cfg ->
                                if (cfg.replacesStockGlyph) {
                                    fpLottie.alpha = 0f
                                    fpLottie.clearColorFilter()
                                } else {
                                    fpLottie.alpha = 1f
                                    if (draftDozeAmount.value >= 0.5f) {
                                        fpLottie.setColorFilter(Color.WHITE)
                                    } else {
                                        fpLottie.clearColorFilter()
                                    }
                                }
                            }
                        }
                    }
            }
        }
        parentView.addView(finger)
        ConstraintSet().apply {
            clone(parentView as ConstraintLayout)
            constrainWidth(lockViewId, sensorBounds.width())
            constrainHeight(lockViewId, sensorBounds.height())
            connect(lockViewId, TOP, PARENT_ID, TOP, sensorBounds.top)
            connect(lockViewId, START, PARENT_ID, START, sensorBounds.left)
            applyTo(parentView)
        }
        LockLayout.applyUdfpsTransform(finger, draftClockTransform.value ?: lockLayout.clockTransform.value)

        if (isLockscreenBlurEnabled()) {
            finger.repeatWhenAttached {
                if (finger.background is GradientDrawable) {
                    val blurDrawable =
                        finger.viewRootImpl.createBackgroundBlurDrawable().apply {
                            setCornerRadius(min(sensorBounds.width(), sensorBounds.height()) / 2.0f)
                            setBlurRadius(
                                context.resources.getDimensionPixelSize(
                                    R.dimen.fingerprint_icon_blur_radius
                                )
                            )
                            setVisible(/* visible */ false, /* restart */ false)
                        }
                    val surfaceDrawable = finger.background as GradientDrawable
                    finger.background = LayerDrawable(arrayOf(blurDrawable, surfaceDrawable))
                }

                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    launch {
                        windowRootViewBlurInteractor.isBlurCurrentlySupported.collect { isSupported
                            ->
                            if (finger.isAttachedToWindow) {
                                if (isSupported) {
                                    startEarlyWakeup()
                                } else {
                                    endEarlyWakeup()
                                }
                            }

                            if (finger.background is LayerDrawable) {
                                val blurDrawable =
                                    (finger.background as LayerDrawable).getDrawable(0)
                                        as BackgroundBlurDrawable
                                blurDrawable.setVisible(isSupported, /* restart */ false)

                                val surfaceDrawable =
                                    (finger.background as LayerDrawable).getDrawable(1)
                                        as GradientDrawable
                                surfaceDrawable.setColor(
                                    context.getColor(
                                        if (isSupported)
                                            com.android.internal.R.color.customColorSurfaceEffect1
                                        else
                                            com.android.internal.R.color
                                                .materialColorSurfaceContainer
                                    )
                                )
                            }
                        }
                    }

                    finger.addOnAttachStateChangeListener(onAttachStateChangeListener)
                }
            }
        }
    }

    /** Realistic Lock Screen charging indication directly above UDFPS (matches real Lock Screen 1:1). */
    private fun setUpChargingIndicator(previewContext: Context, parentView: ConstraintLayout) {
        val density = previewContext.resources.displayMetrics.density
        val bm = previewContext.getSystemService(android.os.BatteryManager::class.java)
        val pct =
            bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                ?.takeIf { it in 0..100 } ?: 100
        val chargingNow = bm?.isCharging ?: false
        val baseLabel =
            when {
                pct >= 100 -> "Charged"
                chargingNow -> "Charging · $pct%"
                else -> "Charged · $pct%"
            }
        val chargeViewId = R.id.keyguard_indication_area
        val chargeTv =
            TextView(previewContext).apply {
                id = chargeViewId
                tag = "yas_charging"
                text = baseLabel
                setTextColor(Color.WHITE)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER
                setShadowLayer(4f * density, 0f, 1.5f * density, Color.argb(140, 0, 0, 0))
            }
        disposables +=
            chargeTv.repeatWhenAttached {
                lifecycleScope.launch {
                    com.android.systemui.yasvara.effects.YasSystemEffectsPolicy.lockChargingStyle.collect { style ->
                        chargeTv.text =
                            when (style) {
                                "ring_watt" -> "⚡ $baseLabel · 33W Turbo"
                                "hyper_orb" -> "✦ $baseLabel · Fast Charge"
                                "minimal" -> "$pct%"
                                else -> baseLabel
                            }
                        boundsTrigger?.invoke()
                    }
                }
            }
        parentView.addView(chargeTv)
        val lockViewId = KeyguardPreviewClockViewBinder.lockViewId
        val hasUdfps = parentView.findViewById<View>(lockViewId) != null
        ConstraintSet().apply {
            clone(parentView)
            constrainWidth(chargeViewId, ConstraintSet.WRAP_CONTENT)
            constrainHeight(chargeViewId, ConstraintSet.WRAP_CONTENT)
            connect(chargeViewId, ConstraintSet.START, PARENT_ID, ConstraintSet.START)
            connect(chargeViewId, ConstraintSet.END, PARENT_ID, ConstraintSet.END)
            if (hasUdfps) {
                connect(chargeViewId, ConstraintSet.BOTTOM, lockViewId, TOP, (18f * density).toInt())
            } else {
                connect(
                    chargeViewId,
                    ConstraintSet.BOTTOM,
                    PARENT_ID,
                    ConstraintSet.BOTTOM,
                    (96f * density).toInt(),
                )
            }
            applyTo(parentView)
        }
        LockLayout.applyChargingTransform(
            chargeTv,
            draftClockTransform.value ?: lockLayout.clockTransform.value,
        )
    }

    private fun setUpClock(previewContext: Context, parentView: ViewGroup) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    clockController.clock?.run {
                        smallClock.events.onTimeTick()
                        largeClock.events.onTimeTick()
                    }
                }
            }
        broadcastDispatcher.registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
            },
        )
        disposables += DisposableHandle { broadcastDispatcher.unregisterReceiver(receiver) }
    }

    private suspend fun updateClockAppearance(clock: ClockController, resources: Resources) {
        val hasClockOverride = previewViewModel.request.getString(KEY_CLOCK_ID) != null
        if (hasClockOverride || clockRegistry.seedColor == null) {
            val seedColor = previewViewModel.seedColor
            val colors = previewViewModel.wallpaperColors
            // Note that when [wallpaperColors] is null, isWallpaperDark is true.
            val isWallpaperDark: Boolean =
                (colors?.colorHints?.and(WallpaperColors.HINT_SUPPORTS_DARK_TEXT)) == 0
            if (seedColor != null) {
                val theme = ThemeConfig(isWallpaperDark, seedColor)
                clock.smallClock.events.onThemeChanged(theme)
                clock.largeClock.events.onThemeChanged(theme)
            } else if (colors != null) {
                // Seed color null means users do not override any color on the clock. The default
                // color will need to use wallpaper's extracted color and consider if the
                // wallpaper's color is dark or light.
                @ThemeStyle.Type
                val style = themeStyle ?: fetchThemeStyleFromSetting().also { themeStyle = it }
                val wallpaperColorScheme = ColorScheme(colors, false, style)
                val lightClockColor = wallpaperColorScheme.accent1.s100
                val darkClockColor = wallpaperColorScheme.accent2.s600

                val theme =
                    ThemeConfig(
                        isWallpaperDark,
                        if (isWallpaperDark) lightClockColor else darkClockColor,
                    )
                clock.smallClock.events.onThemeChanged(theme)
                clock.largeClock.events.onThemeChanged(theme)
            }
        }
        // In clock preview, we should have a seed color for clock
        // before setting clock to clockEventController to avoid updateColor with seedColor == null
        // So in update colors, it should already have the correct theme in clockFaceController
        clockController.clock = clock
        // When set clock to clockController,it will reset fontsize based on context.resources
        // We need to override it with overlaid resources
        clock.largeClock.events.onFontSettingChanged(
            resources.getDimensionPixelSize(clocksR.dimen.large_clock_text_size).toFloat()
        )
        // Re-apply active preview doze amount & optional AOD clock face override onto the new clock
        applyAodClockFaceOverride(clock, draftAodClockFace.value)
        clockController.setPreviewDozeAmount(draftDozeAmount.value)
    }

    @ThemeStyle.Type
    private suspend fun fetchThemeStyleFromSetting(): Int {
        if (android.content.res.Flags.migrateToThemeService()) {
            if (themeManager == null) {
                return ThemeStyle.TONAL_SPOT
            }
            val themeSettings =
                withContext(backgroundDispatcher) { themeManager.themeSettingsOrDefault }
            return themeSettings.themeStyle()
        } else {
            val overlayPackageJson =
                withContext(backgroundDispatcher) {
                    secureSettings.getString(Settings.Secure.THEME_CUSTOMIZATION_OVERLAY_PACKAGES)
                }
            return if (!overlayPackageJson.isNullOrEmpty()) {
                try {
                    val jsonObject = JSONObject(overlayPackageJson)
                    ThemeStyle.valueOf(jsonObject.getString(OVERLAY_CATEGORY_THEME_STYLE))
                } catch (e: JSONException) {
                    Log.i(TAG, "Failed to parse THEME_CUSTOMIZATION_OVERLAY_PACKAGES.", e)
                    ThemeStyle.TONAL_SPOT
                } catch (e: IllegalArgumentException) {
                    Log.i(TAG, "Failed to parse THEME_CUSTOMIZATION_OVERLAY_PACKAGES.", e)
                    ThemeStyle.TONAL_SPOT
                }
            } else {
                ThemeStyle.TONAL_SPOT
            }
        }
    }

    private data class AodDraftState(
        val doze: Float,
        val mode: String?,
        val clockFace: String?,
        val dateStyle: String?,
        val wallpaperPath: String?,
    )

    companion object {
        private const val TAG = "KeyguardPreviewRenderer"
        private const val OVERLAY_CATEGORY_THEME_STYLE = "android.theme.customization.theme_style"
    }
}
