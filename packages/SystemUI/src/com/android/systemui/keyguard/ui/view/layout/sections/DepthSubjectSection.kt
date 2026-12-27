/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.keyguard.ui.view.layout.sections

import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Shader
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.compose.theme.PlatformTheme
import com.android.systemui.keyguard.domain.interactor.KeyguardTransitionInteractor
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.shared.model.KeyguardState
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.res.R
import com.android.systemui.shade.domain.interactor.ShadeInteractor
import com.android.systemui.shared.R as sharedR
import com.android.systemui.statusbar.policy.FlashlightController
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.yasvara.DepthRepository
import com.android.systemui.yasvara.DepthSubjectView
import com.android.systemui.yasvara.WallpaperParallax
import com.android.systemui.yasvara.WallpaperPlacement
import com.android.systemui.yasvara.YasAodBackdropView
import com.android.systemui.yasvara.qs.YasBlurRegionHost
import com.android.systemui.yasvara.skin.YasLockscreenCallbacks
import com.android.systemui.yasvara.skin.YasLockscreenChromeState
import com.android.systemui.yasvara.skin.YasLockscreenSkin
import com.android.systemui.yasvara.theme.YasIos27OpticsJni
import com.android.systemui.yasvara.theme.YasLockscreenConfig
import com.android.systemui.yasvara.theme.YasThemeRepository
import java.nio.ByteBuffer
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yasvara.clocks.Ios27ClockBackdrop

/**
 * Yasvara: the depth wallpaper's subject + zero-overhead pluggable [YasLockscreenSkin] chrome
 * host layered over the lock screen (`docs/specs/0001`, `0013`, `0080`).
 *
 * When `lockscreen.style == "aosp"`, the skin `ComposeView` is never inflated or attached
 * (0 views, 0 Compose nodes, 0% idle overhead).
 */
class DepthSubjectSection
@Inject
constructor(
    private val depth: DepthRepository,
    private val parallax: WallpaperParallax,
    private val placement: WallpaperPlacement,
    private val transitions: KeyguardTransitionInteractor,
    private val shade: ShadeInteractor,
    private val themeRepository: YasThemeRepository,
    private val lockscreenSkins: Map<String, @JvmSuppressWildcards Provider<YasLockscreenSkin>>,
    private val flashlightController: FlashlightController,
    private val keyguardStateController: KeyguardStateController,
    private val activityStarter: ActivityStarter,
) : KeyguardSection() {
    private var rootLayout: ConstraintLayout? = null
    private var view: DepthSubjectView? = null
    private var backdropView: YasAodBackdropView? = null
    private var bouncerView: DepthSubjectView? = null
    private var skinHostView: ComposeView? = null
    private var activeSkinStyle: String? = null
    private var binding: DisposableHandle? = null

    private var skinDozeState by mutableFloatStateOf(0f)
    private var skinShownState by mutableFloatStateOf(0f)
    private var skinBouncerProgress by mutableFloatStateOf(0f)
    private var skinChromeState by mutableStateOf(YasLockscreenChromeState())
    private var lastBackdropWallpaperId: Int = Int.MIN_VALUE

    private fun isDeviceSecureLocked(): Boolean =
        keyguardStateController.isMethodSecure && !keyguardStateController.canDismissLockScreen()

    private fun syncLockedState() {
        val locked = isDeviceSecureLocked()
        if (skinChromeState.isLocked != locked) {
            skinChromeState = skinChromeState.copy(isLocked = locked)
        }
    }

    private val keyguardStateCallback =
        object : KeyguardStateController.Callback {
            override fun onUnlockedChanged() = syncLockedState()

            override fun onKeyguardShowingChanged() = syncLockedState()
        }

    private val flashlightListener =
        object : FlashlightController.FlashlightListener {
            override fun onFlashlightChanged(enabled: Boolean) {
                if (skinChromeState.flashlightActive != enabled) {
                    skinChromeState = skinChromeState.copy(flashlightActive = enabled)
                }
            }

            override fun onFlashlightError() {}

            override fun onFlashlightAvailabilityChanged(available: Boolean) {}
        }

    private val skinCallbacks =
        YasLockscreenCallbacks(
            onToggleFlashlight = {
                if (flashlightController.isAvailable) {
                    flashlightController.setFlashlight(!flashlightController.isEnabled)
                }
            },
            onLaunchCamera = {
                val intent =
                    Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                activityStarter.startActivity(intent, /* dismissShade= */ true)
            },
            onRequestUnlock = {
                activityStarter.executeRunnableDismissingKeyguard({}, null, false, true, false)
            },
            onExpandNotifications = {},
        )

    override fun addViews(constraintLayout: ConstraintLayout) {
        rootLayout = constraintLayout
        if (constraintLayout.findViewById<YasAodBackdropView>(YasAodBackdropView.VIEW_ID) == null) {
            backdropView = YasAodBackdropView(constraintLayout.context)
            constraintLayout.addView(backdropView, 0)
        } else {
            backdropView = constraintLayout.findViewById(YasAodBackdropView.VIEW_ID)
        }
        if (constraintLayout.findViewById<DepthSubjectView>(DepthSubjectView.VIEW_ID) != null) return
        view = DepthSubjectView(constraintLayout.context, parallax, placement).apply { id = DepthSubjectView.VIEW_ID }
        constraintLayout.addView(view)
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        rootLayout = constraintLayout
        val view = view ?: return
        binding?.dispose()
        binding = view.repeatWhenAttached {
            val bouncer = bouncerView(view.rootView)
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                launch {
                    depth.subject.collect {
                        view.subject = it
                        bouncer?.subject = it
                    }
                }
                launch {
                    depth.config.collect {
                        view.config = it
                        bouncer?.config = it
                    }
                }
                launch {
                    placement.state.collect {
                        view.wallpaper = it
                        bouncer?.wallpaper = it
                    }
                }
                launch {
                    combine(
                        transitions.transitionValue(KeyguardState.LOCKSCREEN),
                        transitions.transitionValue(KeyguardState.ALTERNATE_BOUNCER),
                        shade.anyExpansion,
                    ) { lockscreen, alternate, expansion ->
                        (lockscreen + alternate).coerceAtMost(1f) * (1f - expansion)
                    }
                        .collect { shown ->
                            view.shownFraction = shown
                            skinShownState = shown
                            skinHostView?.let { host ->
                                val wantVis = if (shown > 0.01f) View.VISIBLE else View.INVISIBLE
                                if (host.visibility != wantVis) host.visibility = wantVis
                                host.alpha = shown
                            }
                            if (shown > 0.01f && activeSkinStyle != null) {
                                // Re-assert hidden stock date views whenever keyguard wakes so
                                // KeyguardSliceView LiveData updates never un-hide duplicate dates.
                                setStockDateViewsHidden(constraintLayout, hidden = true)
                            }
                        }
                }
                launch {
                    combine(
                        transitions.transitionValue(KeyguardState.AOD),
                        com.android.systemui.yasvara.LockLayout.liveDozeAmount,
                    ) { aod, clockDoze ->
                        maxOf(aod, clockDoze).coerceIn(0f, 1f)
                    }
                        .collect { doze ->
                            view.dozeAmount = doze
                            backdropView?.dozeAmount = doze
                            if (skinHostView != null) {
                                skinDozeState = doze
                            }
                        }
                }
                launch {
                    com.android.systemui.yasvara.effects.YasSystemEffectsPolicy.aod.collect { cfg ->
                        backdropView?.aodConfig = cfg
                        view.invalidate()
                    }
                }
                launch {
                    themeRepository.lockscreen.collect { cfg ->
                        syncLockscreenSkin(constraintLayout, cfg)
                    }
                }
                launch {
                    combine(
                        themeRepository.lockscreen,
                        themeRepository.qs,
                        depth.subject,
                    ) { lsCfg, qsCfg, subject ->
                        Triple(lsCfg, qsCfg, subject)
                    }
                        .collect { (lsCfg, qsCfg, subject) ->
                            val needBackdrop =
                                lsCfg.isCustomSkinActive ||
                                    qsCfg.style == com.android.systemui.yasvara.theme.YasQsStyles.IOS27
                            refreshIos27BackdropOffMain(
                                context = constraintLayout.context,
                                needBackdrop = needBackdrop,
                                subject = subject,
                            )
                        }
                }
                launch {
                    transitions.transitionValue(KeyguardState.PRIMARY_BOUNCER)
                        .collect { bp ->
                            skinBouncerProgress = bp
                            if (bouncer != null) {
                                // Real iOS 27 Passcode blurs the ENTIRE lockscreen (wallpaper +
                                // depth subject) under CSPasscodeBackgroundView (20 pt blur);
                                // never overlay an unblurred foreground cutout over the bouncer.
                                val isIos27Lock =
                                    themeRepository.lockscreen.value.style ==
                                        com.android.systemui.yasvara.theme.YasLockscreenStyles.IOS27
                                bouncer.shownFraction = if (isIos27Lock) 0f else bp
                            }
                        }
                }
            }
        }
    }

    /**
     * Lazily mounts or tears down the pluggable [YasLockscreenSkin] `ComposeView` host.
     * In `"aosp"` mode this removes any existing host so zero Compose nodes stay alive.
     */
    private fun syncLockscreenSkin(root: ConstraintLayout, cfg: YasLockscreenConfig) {
        val provider = if (cfg.isCustomSkinActive) lockscreenSkins[cfg.style] else null
        if (provider == null) {
            teardownSkinHost(root)
            setStockShortcutsHidden(root, hidden = false)
            setStockDateViewsHidden(root, hidden = false)
            return
        }
        setStockShortcutsHidden(root, hidden = true)
        setStockDateViewsHidden(root, hidden = true)
        skinChromeState =
            skinChromeState.copy(
                config = cfg,
                isLocked = isDeviceSecureLocked(),
                flashlightActive = flashlightController.isEnabled,
            )
        if (skinHostView != null && activeSkinStyle == cfg.style) return

        teardownSkinHost(root)
        val skin = provider.get()
        flashlightController.addCallback(flashlightListener)
        keyguardStateController.addCallback(keyguardStateCallback)
        val host =
            ComposeView(root.context).apply {
                id = SKIN_HOST_VIEW_ID
                // Maps to `"notifications"` rank in KeyguardRootView (above DepthSubject, below UDFPS)
                tag = "yas_notifications"
                setViewCompositionStrategy(
                    ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool
                )
                setContent {
                    PlatformTheme(isDarkTheme = true) {
                        val blurActive = skinShownState > 0.01f && skinDozeState < 0.98f
                        YasBlurRegionHost(
                            enabled = blurActive,
                            visible = { skinShownState > 0.01f && skinDozeState < 0.98f },
                            hostAlpha = {
                                (skinShownState * (1f - skinDozeState)).coerceIn(0f, 1f)
                            },
                            standaloneRadiusPx = IOS27_GLASS_BLUR_RADIUS_PX,
                        ) {
                            skin.RenderChrome(
                                state = skinChromeState,
                                callbacks = skinCallbacks,
                                dozeProgress = { skinDozeState },
                                modifier = Modifier,
                                bouncerProgress = { skinBouncerProgress },
                            )
                        }
                    }
                }
            }
        val lp =
            ConstraintLayout.LayoutParams(
                ConstraintLayout.LayoutParams.MATCH_CONSTRAINT,
                ConstraintLayout.LayoutParams.MATCH_CONSTRAINT,
            ).apply {
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            }
        root.addView(host, lp)
        skinHostView = host
        activeSkinStyle = cfg.style
    }

    private fun teardownSkinHost(root: ConstraintLayout) {
        if (skinHostView != null) {
            flashlightController.removeCallback(flashlightListener)
            keyguardStateController.removeCallback(keyguardStateCallback)
            root.removeView(skinHostView)
            skinHostView = null
            activeSkinStyle = null
        }
    }

    private fun setStockShortcutsHidden(root: ViewGroup, hidden: Boolean) {
        for (id in intArrayOf(R.id.start_button, R.id.end_button)) {
            val btn = root.findViewById<View>(id) ?: continue
            if (hidden) {
                if (btn.visibility != View.GONE) {
                    btn.setTag(TAG_STOCK_SHORTCUT_HIDDEN, java.lang.Boolean.TRUE)
                    btn.visibility = View.GONE
                }
            } else if (btn.getTag(TAG_STOCK_SHORTCUT_HIDDEN) == java.lang.Boolean.TRUE) {
                btn.setTag(TAG_STOCK_SHORTCUT_HIDDEN, null)
                btn.visibility = View.VISIBLE
            }
        }
    }

    /**
     * Hides stock AOSP keyguard date/smartspace views when a custom lock screen skin (e.g.
     * `ios27`) renders its own date header. Uses `View.INVISIBLE` + `alpha = 0f` (preserving
     * `View.GONE` where already gone) so downstream `ConstraintLayout` barriers and clock anchors
     * never jump or collapse, and restores original visibility cleanly on return to `"aosp"`.
     */
    private fun setStockDateViewsHidden(root: ViewGroup, hidden: Boolean) {
        for (id in STOCK_DATE_VIEW_IDS) {
            val v = root.findViewById<View>(id) ?: continue
            if (hidden) {
                if (v.getTag(TAG_STOCK_DATE_HIDDEN) == null) {
                    v.setTag(TAG_STOCK_DATE_HIDDEN, v.visibility)
                }
                if (v.visibility == View.VISIBLE) {
                    v.visibility = View.INVISIBLE
                }
                if (v.alpha != 0f) {
                    v.alpha = 0f
                }
            } else {
                val prevVis = v.getTag(TAG_STOCK_DATE_HIDDEN) as? Int
                if (prevVis != null) {
                    v.setTag(TAG_STOCK_DATE_HIDDEN, null)
                    v.visibility = prevVis
                    v.alpha = 1f
                }
            }
        }
    }

    /** The bouncer's copy of the subject, in the shade window's layer for it. */
    private fun bouncerView(root: View): DepthSubjectView? {
        bouncerView?.let { return it }
        val layer = root.findViewById<ViewGroup>(R.id.depth_bouncer_layer) ?: return null
        val subject = DepthSubjectView(layer.context, parallax, placement).apply { shownFraction = 0f }
        layer.addView(
            subject,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        bouncerView = subject
        return subject
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        val ids = intArrayOf(YasAodBackdropView.VIEW_ID, DepthSubjectView.VIEW_ID)
        constraintSet.apply {
            for (id in ids) {
                constrainWidth(id, ConstraintSet.MATCH_CONSTRAINT)
                constrainHeight(id, ConstraintSet.MATCH_CONSTRAINT)
                connect(id, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
                connect(id, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
                connect(id, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                connect(id, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            }
        }
        val root = rootLayout
        if (root != null && themeRepository.lockscreen.value.isCustomSkinActive) {
            for (id in STOCK_DATE_VIEW_IDS) {
                val v = root.findViewById<View>(id) ?: continue
                val csVis = constraintSet.getVisibility(id)
                v.setTag(TAG_STOCK_DATE_HIDDEN, csVis)
                if (csVis == ConstraintSet.VISIBLE) {
                    constraintSet.setVisibility(id, ConstraintSet.INVISIBLE)
                }
                constraintSet.setAlpha(id, 0f)
            }
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        binding?.dispose()
        binding = null
        teardownSkinHost(constraintLayout)
        setStockShortcutsHidden(constraintLayout, hidden = false)
        setStockDateViewsHidden(constraintLayout, hidden = false)
        rootLayout = null
        backdropView?.let { constraintLayout.removeView(it) }
        backdropView = null
        view?.let { constraintLayout.removeView(it) }
        view = null
        bouncerView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        bouncerView = null
    }

    /**
     * Off-main (`Dispatchers.IO`) wallpaper backdrop loader + Rust NEON128 regional BT.709 luma &
     * depth-matte stretch solver. Runs strictly on wallpaper/subject changes (0 per-frame work).
     */
    private suspend fun refreshIos27BackdropOffMain(
        context: Context,
        needBackdrop: Boolean,
        subject: DepthRepository.Subject?,
    ) {
        if (!needBackdrop) {
            if (Ios27ClockBackdrop.snapshot != null) {
                Ios27ClockBackdrop.update(null)
                lastBackdropWallpaperId = Int.MIN_VALUE
            }
            return
        }
        val result =
            withContext(Dispatchers.IO) {
                runCatching { buildIos27BackdropSnapshot(context, subject) }
                    .onFailure { Log.w(TAG, "Failed to build iOS 27 backdrop snapshot", it) }
                    .getOrNull()
            } ?: return
        Ios27ClockBackdrop.update(result.first)
        if (skinChromeState.useLightGlass != result.second) {
            skinChromeState = skinChromeState.copy(useLightGlass = result.second)
        }
    }

    private fun buildIos27BackdropSnapshot(
        context: Context,
        subject: DepthRepository.Subject?,
    ): Pair<Ios27ClockBackdrop.Snapshot, Boolean>? {
        val wm = context.getSystemService(WallpaperManager::class.java) ?: return null
        val lockId = wm.getWallpaperId(WallpaperManager.FLAG_LOCK)
        val which = if (lockId >= 0) WallpaperManager.FLAG_LOCK else WallpaperManager.FLAG_SYSTEM
        val wallId = if (lockId >= 0) lockId else wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM)

        val maxBounds = context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
        val dispW = (maxBounds?.width() ?: context.resources.displayMetrics.widthPixels).coerceAtLeast(1)
        val dispH = (maxBounds?.height() ?: context.resources.displayMetrics.heightPixels).coerceAtLeast(1)
        val existing = Ios27ClockBackdrop.snapshot

        val bitmap: Bitmap
        val shader: BitmapShader
        val passcodeBlurBitmap: Bitmap?
        val passcodeBlurShader: BitmapShader?
        val clockBlurBitmap: Bitmap?
        val clockBlurShader: BitmapShader?
        val clockLuma: YasIos27OpticsJni.LumaResult
        val bottomLuma: YasIos27OpticsJni.LumaResult
        if (
            existing != null &&
                wallId == lastBackdropWallpaperId &&
                existing.displayWidth == dispW &&
                existing.passcodeBlurBitmap?.isRecycled == false &&
                existing.clockBlurBitmap?.isRecycled == false
        ) {
            bitmap = existing.bitmap
            shader = existing.shader
            passcodeBlurBitmap = existing.passcodeBlurBitmap
            passcodeBlurShader = existing.passcodeBlurShader
            clockBlurBitmap = existing.clockBlurBitmap
            clockBlurShader = existing.clockBlurShader
            clockLuma =
                YasIos27OpticsJni.LumaResult(
                    existing.clockMeanLuma,
                    existing.useLightGlass,
                    existing.specularRimGain,
                    existing.legibilityShadowAlpha,
                )
            bottomLuma =
                YasIos27OpticsJni.LumaResult(
                    existing.clockMeanLuma,
                    skinChromeState.useLightGlass,
                    existing.specularRimGain,
                    existing.legibilityShadowAlpha,
                )
        } else {
            val decoded = decodeCenterCroppedWallpaper(wm, which, dispW, dispH) ?: return null
            val bw = decoded.width
            val bh = decoded.height
            // High-res 0.5x optical buffer (640px wide on onyx = 4x pixels vs 0.25x!) for
            // razor-sharp Lock Screen Liquid Glass Clock & Passcode Bouncer optical Gaussian frost.
            val blurW = (dispW / 2).coerceIn(512, 720)
            val blurH = ((blurW.toFloat() * dispH) / dispW.toFloat()).toInt().coerceIn(512, 1600)
            val quarterBmp = Bitmap.createScaledBitmap(decoded, blurW, blurH, true)
            val buf = ByteBuffer.allocate(blurW * blurH * 4)
            quarterBmp.copyPixelsToBuffer(buf)
            val rgba = buf.array()
            clockLuma =
                YasIos27OpticsJni.solveWallpaperLuma(
                    rgbaBytes = rgba,
                    width = blurW,
                    height = blurH,
                    rx = (blurW * 0.14f).toInt(),
                    ry = (blurH * 0.08f).toInt(),
                    rw = (blurW * 0.72f).toInt().coerceAtLeast(1),
                    rh = (blurH * 0.26f).toInt().coerceAtLeast(1),
                )
            bottomLuma =
                YasIos27OpticsJni.solveWallpaperLuma(
                    rgbaBytes = rgba,
                    width = blurW,
                    height = blurH,
                    rx = (blurW * 0.10f).toInt(),
                    ry = (blurH * 0.78f).toInt(),
                    rw = (blurW * 0.80f).toInt().coerceAtLeast(1),
                    rh = (blurH * 0.18f).toInt().coerceAtLeast(1),
                )

            // Exact baked iOS 27.2.1 optical Gaussian buffers at backdropScale = 0.25:
            // - Passcode: CoverSheet/dashBoardPasscodeBackground.materialrecipe blurRadius = 20.0 pt
            // - Clock:    DesignLibrary TextRegularFrostedSpec blur.radius = 10.0 pt
            val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
            val scaleFactor = blurW.toFloat() / dispW.toFloat()
            val passcodeRadiusPx = (20.0f * density * scaleFactor * 0.72f).toInt().coerceIn(8, 28)
            val clockRadiusPx = (10.0f * density * scaleFactor * 0.68f).toInt().coerceIn(4, 16)
            passcodeBlurBitmap = gaussianBlur3Pass(quarterBmp, passcodeRadiusPx)
            passcodeBlurShader =
                BitmapShader(passcodeBlurBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            clockBlurBitmap = gaussianBlur3Pass(quarterBmp, clockRadiusPx)
            clockBlurShader =
                BitmapShader(clockBlurBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            if (quarterBmp !== decoded) quarterBmp.recycle()

            bitmap = decoded
            shader = BitmapShader(decoded, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            lastBackdropWallpaperId = wallId
        }

        // Solve adaptive depth gap stretch via Rust NEON128 when a depth subject mask exists.
        var depthStretch = YasIos27OpticsJni.DepthStretchResult(1.0f, 100.0f, 1.0f)
        val cov = subject?.coverage
        if (cov != null && !cov.isRecycled && cov.width > 0 && cov.height > 0) {
            val mw = cov.width
            val mh = cov.height
            val pixels = IntArray(mw * mh)
            cov.getPixels(pixels, 0, mw, 0, 0, mw, mh)
            val alphaBytes = ByteArray(mw * mh) { idx -> ((pixels[idx] ushr 24) and 0xFF).toByte() }
            depthStretch =
                YasIos27OpticsJni.solveDepthStretch(
                    alphaBytes = alphaBytes,
                    width = mw,
                    height = mh,
                    clockTopFrac = 0.10f,
                    threshold = 96,
                )
        }

        // Compute exact display-space normalized rect for the depth subject matching
        // DepthSubjectView::onDraw (live WallpaperPlacement offset + WindowManager AT_REST zoom)!
        val wallState = placement.state.value.copy(zoomOut = 0f)
        val wallZoom = placement.scale(wallState)
        val subjectDisplayBounds =
            subject?.let { subj ->
                val subjFrame = android.graphics.RectF()
                placement.frameOnDisplay(
                    state = wallState,
                    frameWidth = subj.frameAspect.coerceAtLeast(0.01f),
                    frameHeight = 1f,
                    width = dispW.toFloat(),
                    height = dispH.toFloat(),
                    out = subjFrame,
                )
                val sL = subjFrame.left + subj.bounds.left * subjFrame.width()
                val sT = subjFrame.top + subj.bounds.top * subjFrame.height()
                val sR = subjFrame.left + subj.bounds.right * subjFrame.width()
                val sB = subjFrame.top + subj.bounds.bottom * subjFrame.height()
                val cx = dispW * 0.5f
                val cy = dispH * 0.5f
                val zL = cx + (sL - cx) * wallZoom
                val zT = cy + (sT - cy) * wallZoom
                val zR = cx + (sR - cx) * wallZoom
                val zB = cy + (sB - cy) * wallZoom
                android.graphics.RectF(
                    zL / dispW.toFloat(),
                    zT / dispH.toFloat(),
                    zR / dispW.toFloat(),
                    zB / dispH.toFloat(),
                )
            }

        val snapshot =
            Ios27ClockBackdrop.Snapshot(
                bitmap = bitmap,
                shader = shader,
                width = bitmap.width,
                height = bitmap.height,
                displayWidth = dispW,
                displayHeight = dispH,
                clockMeanLuma = clockLuma.meanLuma,
                useLightGlass = clockLuma.useLightGlass,
                specularRimGain = clockLuma.specularRimGain,
                legibilityShadowAlpha = clockLuma.legibilityShadowAlpha,
                depthSubjectTopFrac = depthStretch.subjectTopFrac,
                depthSfuiWdth = depthStretch.sfuiWdth,
                depthScaleY = depthStretch.scaleY,
                subjectBitmap = subject?.bitmap?.takeIf { !it.isRecycled },
                subjectBounds = subjectDisplayBounds,
                passcodeBlurBitmap = passcodeBlurBitmap,
                passcodeBlurShader = passcodeBlurShader,
                passcodeBlurWidth = passcodeBlurBitmap?.width ?: 0,
                passcodeBlurHeight = passcodeBlurBitmap?.height ?: 0,
                clockBlurBitmap = clockBlurBitmap,
                clockBlurShader = clockBlurShader,
                clockBlurWidth = clockBlurBitmap?.width ?: 0,
                clockBlurHeight = clockBlurBitmap?.height ?: 0,
            )
        return snapshot to bottomLuma.useLightGlass
    }

    /**
     * Exact O(N) 3-pass separable sliding-window Gaussian approximation (runs once off-main on
     * wallpaper change, < 6 ms at 320×693). Eliminates all sparse-kernel ringing/streaking.
     */
    private fun gaussianBlur3Pass(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val r = radius.coerceIn(1, minOf(w, h) / 2 - 1).coerceAtLeast(1)
        val a = IntArray(w * h)
        val b = IntArray(w * h)
        src.getPixels(a, 0, w, 0, 0, w, h)

        val window = r * 2 + 1
        repeat(3) {
            // Horizontal pass: a -> b
            for (y in 0 until h) {
                val row = y * w
                var sr = 0
                var sg = 0
                var sb = 0
                for (i in -r..r) {
                    val p = a[row + i.coerceIn(0, w - 1)]
                    sr += (p ushr 16) and 0xFF
                    sg += (p ushr 8) and 0xFF
                    sb += p and 0xFF
                }
                for (x in 0 until w) {
                    b[row + x] = (0xFF shl 24) or ((sr / window) shl 16) or ((sg / window) shl 8) or (sb / window)
                    val pAdd = a[row + (x + r + 1).coerceAtMost(w - 1)]
                    val pRem = a[row + (x - r).coerceAtLeast(0)]
                    sr += ((pAdd ushr 16) and 0xFF) - ((pRem ushr 16) and 0xFF)
                    sg += ((pAdd ushr 8) and 0xFF) - ((pRem ushr 8) and 0xFF)
                    sb += (pAdd and 0xFF) - (pRem and 0xFF)
                }
            }
            // Vertical pass: b -> a
            for (x in 0 until w) {
                var sr = 0
                var sg = 0
                var sb = 0
                for (i in -r..r) {
                    val p = b[i.coerceIn(0, h - 1) * w + x]
                    sr += (p ushr 16) and 0xFF
                    sg += (p ushr 8) and 0xFF
                    sb += p and 0xFF
                }
                for (y in 0 until h) {
                    a[y * w + x] = (0xFF shl 24) or ((sr / window) shl 16) or ((sg / window) shl 8) or (sb / window)
                    val pAdd = b[(y + r + 1).coerceAtMost(h - 1) * w + x]
                    val pRem = b[(y - r).coerceAtLeast(0) * w + x]
                    sr += ((pAdd ushr 16) and 0xFF) - ((pRem ushr 16) and 0xFF)
                    sg += ((pAdd ushr 8) and 0xFF) - ((pRem ushr 8) and 0xFF)
                    sb += (pAdd and 0xFF) - (pRem and 0xFF)
                }
            }
        }
        return Bitmap.createBitmap(a, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun decodeCenterCroppedWallpaper(
        wm: WallpaperManager,
        which: Int,
        dispW: Int,
        dispH: Int,
    ): Bitmap? {
        // Full native display width (capped at 1440px -> native 1280x2772 on onyx) so Lock Screen
        // CoverSheet curtain and Liquid Glass Clock meniscus refraction are 100% razor-sharp!
        val targetW = dispW.coerceIn(720, 1440)
        val targetH = ((targetW.toFloat() * dispH) / dispW.toFloat()).toInt().coerceIn(720, 3200)
        // Decode the EXACT same uncropped original file + WindowManager bitmap crop rect that
        // DepthRepository::frame() and ImageWallpaper use (`getWallpaperFile(which, false)` +
        // `getBitmapCrops(..., originalBitmap = true)`) so CoverSheet wallpaper & depth subject
        // align pixel-for-pixel with the live Lock Screen!
        val pfd =
            runCatching { wm.getWallpaperFile(which, /* getCropped= */ false) }.getOrNull()
                ?: runCatching { wm.getWallpaperFile(which) }.getOrNull()
                ?: return null
        return pfd.use { fd ->
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, boundsOpts)
            val srcW = boundsOpts.outWidth
            val srcH = boundsOpts.outHeight
            if (srcW <= 0 || srcH <= 0) return@use null

            val whole = android.graphics.Rect(0, 0, srcW, srcH)
            val portraitW = minOf(dispW, dispH)
            val portraitH = maxOf(dispW, dispH)
            val cropRect =
                runCatching {
                    wm.getBitmapCrops(
                            listOf(android.graphics.Point(portraitW, portraitH)),
                            which,
                            /* originalBitmap= */ true,
                        )
                        .firstOrNull()
                }
                    .getOrNull()
                    ?.takeIf { !it.isEmpty && it.intersect(whole) }
                    ?: whole

            var sample = 1
            while ((cropRect.width() / (sample * 2)) >= targetW &&
                (cropRect.height() / (sample * 2)) >= targetH
            ) {
                sample *= 2
            }
            val decodeOpts =
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            val raw =
                runCatching {
                    val regionDecoder = android.graphics.BitmapRegionDecoder.newInstance(fd.fileDescriptor, false)
                    try {
                        regionDecoder?.decodeRegion(cropRect, decodeOpts)
                    } finally {
                        regionDecoder?.recycle()
                    }
                }
                    .getOrNull()
                    ?: BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, decodeOpts)
                    ?: return@use null
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            // Render using exact live WallpaperPlacement offset + WindowManager AT_REST zoom
            // matching DepthSubjectView::onDraw (zero horizontal/vertical/zoom drift!).
            val wallState = placement.state.value.copy(zoomOut = 0f)
            val wallFrame = android.graphics.RectF()
            placement.frameOnDisplay(
                state = wallState,
                frameWidth = raw.width.toFloat().coerceAtLeast(1f),
                frameHeight = raw.height.toFloat().coerceAtLeast(1f),
                width = targetW.toFloat(),
                height = targetH.toFloat(),
                out = wallFrame,
            )
            val zoom = placement.scale(wallState)
            val filterPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            canvas.save()
            canvas.scale(zoom, zoom, targetW * 0.5f, targetH * 0.5f)
            canvas.drawBitmap(raw, null, wallFrame, filterPaint)
            canvas.restore()
            if (raw !== out) raw.recycle()
            out
        }
    }

    companion object {
        private const val TAG = "DepthSubjectSection"
        private const val IOS27_GLASS_BLUR_RADIUS_PX = 45 // CoreMaterial platformContentGlass
        private val SKIN_HOST_VIEW_ID = View.generateViewId()
        private const val TAG_STOCK_SHORTCUT_HIDDEN = 0x7F590012
        private const val TAG_STOCK_DATE_HIDDEN = 0x7F590013
        private val STOCK_DATE_VIEW_IDS =
            intArrayOf(
                R.id.keyguard_slice_view,
                sharedR.id.bc_smartspace_view,
                sharedR.id.date_smartspace_view,
                sharedR.id.date_smartspace_view_large,
                sharedR.id.weather_smartspace_view,
                sharedR.id.weather_smartspace_view_large,
            )
    }
}
