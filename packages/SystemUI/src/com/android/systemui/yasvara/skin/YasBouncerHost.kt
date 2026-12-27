/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skin

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.compose.theme.PlatformTheme
import com.android.keyguard.KeyguardPINView
import com.android.keyguard.KeyguardSecurityContainer
import com.android.keyguard.KeyguardSecurityViewFlipper
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.res.R
import com.android.systemui.yasvara.qs.YasBlurRegionHost
import com.android.systemui.yasvara.theme.YasLockscreenConfig
import com.android.systemui.yasvara.theme.YasThemeRepository
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.DisposableHandle
import org.yasvara.clocks.Ios27ClockBackdrop

/**
 * Dagger-injected zero-overhead bridge mounting pluggable [YasBouncerSkin] implementations
 * (`"ios27"`, etc.) inside AOSP's live [KeyguardPINView].
 *
 * When `lockscreen.style == "aosp"` (or no matching skin is bound), ZERO [ComposeView] instances
 * are inflated and stock `pin_container` / message / ECA views remain completely untouched.
 */
@SysUISingleton
class YasBouncerHost
@Inject
constructor(
    private val themeRepository: YasThemeRepository,
    private val bouncerSkins: Map<String, @JvmSuppressWildcards Provider<YasBouncerSkin>>,
) {
    /** Java-friendly callbacks forwarded from a pluggable [YasBouncerSkin] into AOSP Keyguard. */
    interface HostCallbacks {
        fun onTouchDown()

        fun onDigit(digit: Char)

        fun onBackspace()

        fun onClearAll()

        fun onConfirm()

        fun onEmergency()

        fun onCancel()
    }

    /**
     * Attaches a live theme observer to [pinView] and returns a [YasPinBouncerBridge] handle for
     * Java controllers (`KeyguardPinViewController`) to push PIN entry, confirm-button, lockout,
     * and error-shake state into the active skin.
     */
    fun attach(
        pinView: KeyguardPINView,
        expectedLength: Int,
        showConfirmButton: Boolean,
        callbacks: HostCallbacks,
    ): YasPinBouncerBridge =
        YasPinBouncerBridge(
            pinView = pinView,
            themeRepository = themeRepository,
            bouncerSkins = bouncerSkins,
            initialExpectedLength = expectedLength,
            initialShowConfirmButton = showConfirmButton,
            callbacks = callbacks,
        )

    companion object {
        /**
         * True while a pluggable full-bleed custom bouncer skin (e.g. `"ios27"`) is attached to
         * [KeyguardPINView]. Allows [KeyguardSecurityContainer] to drop its stock top/bottom
         * padding so custom skins render 100% edge-to-edge without top/bottom dark bars.
         */
        @JvmField @Volatile var isCustomBouncerActive: Boolean = false
    }
}

/**
 * Per-attachment host controller mounted inside [KeyguardPINView]. Safe to keep attached in
 * `"aosp"` mode (zero Compose inflation until a custom `lockscreen.style` becomes active).
 */
class YasPinBouncerBridge
internal constructor(
    private val pinView: KeyguardPINView,
    private val themeRepository: YasThemeRepository,
    private val bouncerSkins: Map<String, @JvmSuppressWildcards Provider<YasBouncerSkin>>,
    initialExpectedLength: Int,
    initialShowConfirmButton: Boolean,
    private val callbacks: YasBouncerHost.HostCallbacks,
) {
    private var composeView: ComposeView? = null
    private var activeStyle: String? = null
    private var binding: DisposableHandle? = null
    private var detached = false

    private val savedVisibilities = LinkedHashMap<Int, Int>(STOCK_VIEW_IDS.size)
    private var savedMaxWidth: Int = 0
    private var savedContainerPadding: IntArray? = null
    private var savedFlipperPadding: IntArray? = null
    private var hasExplicitUseLightGlass = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private var enteredLengthState by mutableIntStateOf(0)
    private var expectedLengthState by mutableIntStateOf(initialExpectedLength)
    private var showConfirmState by mutableStateOf(initialShowConfirmButton)
    private var promptMessageState by mutableStateOf<String?>(null)
    private var errorNonceState by mutableIntStateOf(0)
    private var appearNonceState by mutableIntStateOf(1)
    private var useLightGlassState by mutableStateOf(Ios27ClockBackdrop.snapshot?.useLightGlass ?: false)

    private val skinCallbacks =
        YasBouncerCallbacks(
            onTouchDown = { callbacks.onTouchDown() },
            onDigitPressed = { digit -> callbacks.onDigit(digit) },
            onBackspace = { callbacks.onBackspace() },
            onClearAll = { callbacks.onClearAll() },
            onConfirm = { callbacks.onConfirm() },
            onEmergency = { callbacks.onEmergency() },
            onCancel = { callbacks.onCancel() },
        )

    private val backdropListener: () -> Unit = {
        if (!detached && !hasExplicitUseLightGlass) {
            val useLight = Ios27ClockBackdrop.snapshot?.useLightGlass ?: false
            if (Looper.myLooper() == Looper.getMainLooper()) {
                useLightGlassState = useLight
            } else {
                mainHandler.post {
                    if (!detached && !hasExplicitUseLightGlass) {
                        useLightGlassState = useLight
                    }
                }
            }
        }
    }

    init {
        // Apply current theme synchronously on attach so active custom skins never flash the
        // stock Material You keypad on frame 0 (strictly a no-op in "aosp").
        syncSkin(themeRepository.lockscreen.value)
        binding =
            pinView.repeatWhenAttached {
                repeatOnLifecycle(Lifecycle.State.CREATED) {
                    themeRepository.lockscreen.collect { cfg -> syncSkin(cfg) }
                }
            }
    }

    fun updateEnteredLength(len: Int) {
        if (detached) return
        ensureStockViewsHidden()
        val clamped = len.coerceAtLeast(0)
        if (enteredLengthState != clamped) {
            enteredLengthState = clamped
        }
    }

    fun updateExpectedLength(len: Int) {
        if (detached) return
        if (expectedLengthState != len) {
            expectedLengthState = len
        }
    }

    fun updateShowConfirm(show: Boolean) {
        if (detached) return
        ensureStockViewsHidden()
        if (showConfirmState != show) {
            showConfirmState = show
        }
    }

    fun updatePromptMessage(msg: String?) {
        if (detached) return
        ensureStockViewsHidden()
        val normalized = msg?.takeIf { it.isNotBlank() }
        if (promptMessageState != normalized) {
            promptMessageState = normalized
        }
    }

    fun triggerErrorShake() {
        if (detached) return
        ensureStockViewsHidden()
        errorNonceState++
    }

    fun triggerAppearAnimation() {
        if (detached) return
        ensureStockViewsHidden()
        appearNonceState++
    }

    fun updateUseLightGlass(useLight: Boolean) {
        if (detached) return
        hasExplicitUseLightGlass = true
        if (useLightGlassState != useLight) {
            useLightGlassState = useLight
        }
    }

    fun detach() {
        if (detached) return
        detached = true
        binding?.dispose()
        binding = null
        teardownCustomSkin()
    }

    private fun syncSkin(cfg: YasLockscreenConfig) {
        if (detached) return
        val provider = if (cfg.isCustomSkinActive) bouncerSkins[cfg.style] else null
        if (provider == null) {
            teardownCustomSkin()
            return
        }
        if (composeView != null && activeStyle == cfg.style) {
            hideStockViews()
            return
        }

        teardownCustomSkin()
        hideStockViews()
        expandFlipperWidthIfNeeded()
        YasBouncerHost.isCustomBouncerActive = true
        applyEdgeToEdgeContainerPadding()

        if (!hasExplicitUseLightGlass) {
            useLightGlassState = Ios27ClockBackdrop.snapshot?.useLightGlass ?: false
        }
        Ios27ClockBackdrop.addListener(backdropListener)

        val skin = provider.get()
        val host =
            ComposeView(pinView.context).apply {
                clipChildren = false
                clipToPadding = false
                setViewCompositionStrategy(
                    ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool
                )
                setContent {
                    PlatformTheme(isDarkTheme = true) {
                        YasBlurRegionHost(
                            enabled = true,
                            visible = { pinView.isAttachedToWindow && pinView.visibility == View.VISIBLE },
                            hostAlpha = { pinView.alpha },
                            standaloneRadiusPx = STANDALONE_GLASS_RADIUS_PX,
                        ) {
                            skin.RenderBouncer(
                                enteredLength = enteredLengthState,
                                expectedLength = expectedLengthState,
                                errorNonce = errorNonceState,
                                useLightGlass = useLightGlassState,
                                callbacks = skinCallbacks,
                                modifier = Modifier,
                                showConfirmButton = showConfirmState,
                                promptMessage = promptMessageState,
                                appearNonce = appearNonceState,
                            )
                        }
                    }
                }
            }

        pinView.addView(
            host,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        composeView = host
        activeStyle = cfg.style
    }

    private fun teardownCustomSkin() {
        Ios27ClockBackdrop.removeListener(backdropListener)
        composeView?.let { host ->
            pinView.removeView(host)
            composeView = null
        }
        val wasActive = activeStyle != null
        activeStyle = null
        if (wasActive) {
            YasBouncerHost.isCustomBouncerActive = false
            restoreContainerPadding()
        }
        restoreStockViews()
        restoreFlipperWidthIfNeeded()
    }

    private fun findSecurityContainer(): KeyguardSecurityContainer? {
        var cur = pinView.parent
        while (cur is View) {
            if (cur is KeyguardSecurityContainer) return cur
            cur = cur.parent
        }
        return null
    }

    private fun applyEdgeToEdgeContainerPadding() {
        val container = findSecurityContainer() ?: return
        if (savedContainerPadding == null) {
            savedContainerPadding =
                intArrayOf(
                    container.paddingLeft,
                    container.paddingTop,
                    container.paddingRight,
                    container.paddingBottom,
                )
        }
        if (
            container.paddingLeft != 0 ||
                container.paddingTop != 0 ||
                container.paddingRight != 0 ||
                container.paddingBottom != 0
        ) {
            container.setPadding(0, 0, 0, 0)
        }
        container.clipToPadding = false
        container.clipChildren = false
        (pinView.parent as? ViewGroup)?.apply {
            if (savedFlipperPadding == null) {
                savedFlipperPadding =
                    intArrayOf(paddingLeft, paddingTop, paddingRight, paddingBottom)
            }
            if (paddingLeft != 0 || paddingTop != 0 || paddingRight != 0 || paddingBottom != 0) {
                setPadding(0, 0, 0, 0)
            }
            clipToPadding = false
            clipChildren = false
        }
        container.requestApplyInsets()
    }

    private fun restoreContainerPadding() {
        val container = findSecurityContainer()
        val saved = savedContainerPadding
        savedContainerPadding = null
        if (container != null && saved != null && saved.size == 4) {
            container.setPadding(saved[0], saved[1], saved[2], saved[3])
            container.requestApplyInsets()
        }
        val savedFlipper = savedFlipperPadding
        savedFlipperPadding = null
        if (savedFlipper != null && savedFlipper.size == 4) {
            (pinView.parent as? ViewGroup)?.setPadding(
                savedFlipper[0],
                savedFlipper[1],
                savedFlipper[2],
                savedFlipper[3],
            )
        }
    }

    private fun ensureStockViewsHidden() {
        if (activeStyle != null) {
            hideStockViews()
            applyEdgeToEdgeContainerPadding()
        }
    }

    private fun hideStockViews() {
        for (id in STOCK_VIEW_IDS) {
            val view = pinView.findViewById<View>(id) ?: continue
            if (!savedVisibilities.containsKey(id)) {
                savedVisibilities[id] = view.visibility
            }
            if (view.visibility != View.GONE) {
                view.visibility = View.GONE
            }
        }
    }

    private fun restoreStockViews() {
        if (savedVisibilities.isEmpty()) return
        for ((id, prevVisibility) in savedVisibilities) {
            val view = pinView.findViewById<View>(id) ?: continue
            if (view.visibility != prevVisibility) {
                view.visibility = prevVisibility
            }
        }
        savedVisibilities.clear()
    }

    private fun expandFlipperWidthIfNeeded() {
        val lp = pinView.layoutParams as? KeyguardSecurityViewFlipper.LayoutParams ?: return
        if (lp.maxWidth > 0) {
            savedMaxWidth = lp.maxWidth
            lp.maxWidth = 0
            pinView.requestLayout()
        }
    }

    private fun restoreFlipperWidthIfNeeded() {
        if (savedMaxWidth <= 0) return
        val lp = pinView.layoutParams as? KeyguardSecurityViewFlipper.LayoutParams
        if (lp != null) {
            lp.maxWidth = savedMaxWidth
            pinView.requestLayout()
        }
        savedMaxWidth = 0
    }

    private companion object {
        const val STANDALONE_GLASS_RADIUS_PX = 64

        val STOCK_VIEW_IDS =
            intArrayOf(
                R.id.pin_container,
                R.id.bouncer_message_area,
                R.id.bouncer_message_view,
                R.id.keyguard_selector_fade_container,
            )
    }
}
