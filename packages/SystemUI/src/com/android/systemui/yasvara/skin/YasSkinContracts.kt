/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skin

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ScrollState
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.plugins.VolumeDialogController
import com.android.systemui.qs.composefragment.viewmodel.QSFragmentComposeViewModel
import com.android.systemui.yasvara.powermenu.YasPowerMenuCallbacks
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.theme.YasHyperColorModes
import com.android.systemui.yasvara.theme.YasLockscreenConfig
import com.android.systemui.yasvara.theme.YasQsConfig
import com.android.systemui.yasvara.theme.YasQsStyles

/**
 * How an active QS tile/card paints itself:
 * - [LIGHT_PILL_COLORED_ICON]: HyperOS 4 signature (luminous frosted white pill + vibrant semantic icon).
 * - [COLORED_FILL_WHITE_ICON]: ColorOS 16 / HyperOS Classic (vibrant colored surface + crisp white icon).
 */
enum class YasActiveSurfaceStyle {
    LIGHT_PILL_COLORED_ICON,
    COLORED_FILL_WHITE_ICON,
}

/**
 * Immutable data-driven visual token table for any Yasvara OEM skin (`hyperos4`, `coloros`, etc.).
 * Shared primitives in `yasvara.ui` read these tokens via [LocalYasSkinTokens] so adding a new OEM
 * theme requires ZERO duplicated slider/card/dialog/glass code.
 */
@Immutable
data class YasSkinTokens(
    val id: String,
    val horizontalMargin: Dp,
    val horizontalGutter: Dp,
    val verticalGutter: Dp,
    val cardCornerRadius: Dp,
    val mediaCornerRadius: Dp,
    val tileCornerRadius: Dp,
    val detailSheetCornerRadius: Dp,
    val heroCardHeight: Dp,
    val tallModuleHeight: Dp,
    val tileSize: Dp,
    val tileIconSize: Dp,
    val cardIconSize: Dp,
    val sliderIconSize: Dp,
    val activeStyle: YasActiveSurfaceStyle,
    val activeLightSurface: Color,
    val activeLightGlassSurface: Color,
    val inactiveSurface: Color,
    val inactiveGlassSurface: Color,
    val unavailableSurface: Color,
    val sliderTrack: Color,
    val sliderTrackGlass: Color,
    val sliderFill: Color,
    val sliderFillGlass: Color,
    val luminousBorder: Color,
    val activeBorder: Color,
    val accentBlue: Color,
    val accentGreen: Color,
    val accentAmber: Color,
    val accentRed: Color,
    val accentPurple: Color,
    val brightnessIconTint: Color,
    val volumeIconTint: Color,
    val inactiveIconTint: Color,
    val pressScale: Float,
    val heroPressScale: Float = 0.92f,
    val pressDownSpring: SpringSpec<Float> = spring(dampingRatio = 1.0f, stiffness = 395.0f),
    val pressSpring: SpringSpec<Float>,
    val stateColorSpring: SpringSpec<Color> = spring(dampingRatio = 0.95f, stiffness = 322.2f),
    val revealSpring: SpringSpec<Float>,
    val overDragSpring: SpringSpec<Float>,
    val pullStartScale: Float = 0.65f,
    val pullPivotX: Float = 0.92f,
    val tileHeightRatio: Float = 1f,
) {
    fun withTileShape(tileShape: String): YasSkinTokens =
        when (tileShape.trim().lowercase()) {
            "rounded" ->
                copy(
                    tileCornerRadius = 12.dp,
                    cardCornerRadius = 14.dp,
                    tileHeightRatio = 1f,
                )
            "squircle" ->
                copy(
                    tileCornerRadius = 20.dp,
                    cardCornerRadius = 22.dp,
                    tileHeightRatio = 1f,
                )
            "pill" ->
                copy(
                    tileCornerRadius = tileSize / 2,
                    cardCornerRadius = heroCardHeight / 2,
                    tileHeightRatio = 0.72f,
                )
            "circle" ->
                copy(
                    tileCornerRadius = tileSize / 2,
                    tileHeightRatio = 1f,
                )
            else -> this
        }
    fun semanticAccentFor(spec: String): Color {
        val key = spec.lowercase()
        return when {
            key == "cell" || key == "internet" || key == "hotspot" || key == "battery" ||
                key == "saver" || key == "data_saver" -> accentGreen
            key == "flashlight" || key == "night" || key == "battery_share" ||
                key == "reduce_brightness" || key == "caffeine" || key == "aod" -> accentAmber
            key == "mute" || key == "sound" || key == "ringer" || key == "screenrecord" ||
                key == "cameratoggle" || key == "mictoggle" -> accentRed
            key == "dnd" || key == "bedtime" || key == "dark" || key == "color_correction" ||
                key == "inversion" -> accentPurple
            else -> accentBlue
        }
    }

    fun resolveTileColors(
        spec: String,
        active: Boolean,
        unavailable: Boolean,
        colorMode: String,
        hasGlass: Boolean,
        monet: ColorScheme,
    ): YasResolvedTileColors {
        if (unavailable) {
            return YasResolvedTileColors(
                container = if (hasGlass) Color(0x16000000) else unavailableSurface,
                icon = Color(0x70FFFFFF),
                title = Color(0x80FFFFFF),
                subtitle = Color(0x55FFFFFF),
            )
        }
        if (!active) {
            return YasResolvedTileColors(
                container = if (hasGlass) inactiveGlassSurface else inactiveSurface,
                icon = Color.White,
                title = Color.White,
                subtitle = Color(0x99FFFFFF),
            )
        }
        val semantic = semanticAccentFor(spec)
        if (colorMode == YasHyperColorModes.YASVARA_MONET) {
            return YasResolvedTileColors(
                container =
                    if (hasGlass) monet.primaryContainer.copy(alpha = 0.80f) else monet.primaryContainer,
                icon = monet.onPrimaryContainer,
                title = monet.onPrimaryContainer,
                subtitle = monet.onPrimaryContainer.copy(alpha = 0.72f),
            )
        }
        val useColoredFill =
            colorMode == YasHyperColorModes.HYPEROS_CLASSIC ||
                activeStyle == YasActiveSurfaceStyle.COLORED_FILL_WHITE_ICON
        return if (useColoredFill) {
            YasResolvedTileColors(
                container = if (hasGlass) semantic.copy(alpha = 0.86f) else semantic,
                icon = Color.White,
                title = Color.White,
                subtitle = Color(0xD9FFFFFF),
            )
        } else {
            YasResolvedTileColors(
                container = if (hasGlass) activeLightGlassSurface else activeLightSurface,
                icon = semantic,
                title = Color(0xFF0A0A0A),
                subtitle = Color(0x8A000000),
            )
        }
    }
}

@Immutable
data class YasResolvedTileColors(
    val container: Color,
    val icon: Color,
    val title: Color,
    val subtitle: Color,
)

/** Ambient skin tokens consumed by shared `yasvara.ui` primitives. */
val LocalYasSkinTokens = staticCompositionLocalOf<YasSkinTokens> { DEFAULT_HYPEROS4_TOKENS }

/** Default HyperOS 4 (`OS4.0.4.0.XOLCNXM`) Liquid Glass token table. */
val DEFAULT_HYPEROS4_TOKENS =
    YasSkinTokens(
        id = "hyperos4",
        horizontalMargin = 20.dp,
        horizontalGutter = 12.dp,
        verticalGutter = 14.dp,
        cardCornerRadius = 24.dp,
        mediaCornerRadius = 24.dp,
        tileCornerRadius = 34.dp, // Full 68dp circle
        detailSheetCornerRadius = 36.dp, // detail_panel_background_corner_radius = 36dp
        heroCardHeight = 71.5.dp,
        tallModuleHeight = 157.dp,
        tileSize = 68.dp,
        tileIconSize = 30.dp,
        cardIconSize = 28.dp,
        sliderIconSize = 28.dp,
        activeStyle = YasActiveSurfaceStyle.LIGHT_PILL_COLORED_ICON,
        activeLightSurface = Color(0xF5FFFFFF),
        activeLightGlassSurface = Color(0xF2FFFFFF),
        inactiveSurface = Color(0x5C1A202A),
        inactiveGlassSurface = Color(0x26FFFFFF),
        unavailableSurface = Color(0x24FFFFFF),
        sliderTrack = Color(0x5C1A202A),
        sliderTrackGlass = Color(0x26FFFFFF),
        sliderFill = Color(0xF5FFFFFF),
        sliderFillGlass = Color(0xF2FFFFFF),
        luminousBorder = Color(0x59FFFFFF),
        activeBorder = Color(0x8CFFFFFF),
        accentBlue = Color(0xFF2672FF),
        accentGreen = Color(0xFF1DCD3A),
        accentAmber = Color(0xFFFF9800),
        accentRed = Color(0xFFFF4F3F),
        accentPurple = Color(0xFF7767F9),
        brightnessIconTint = Color(0xFFFF9800),
        volumeIconTint = Color(0xFF2672FF),
        inactiveIconTint = Color(0xFFB8C0CC),
        pressScale = 0.85f, // HyperOS 4 (max(w,h)-40px)/max(w,h) for 68dp circle
        heroPressScale = 0.92f, // HyperOS 4 ~0.92 for 2x1 card
        pressDownSpring = spring(dampingRatio = 1.00f, stiffness = 420.0f),
        pressSpring = spring(dampingRatio = 0.95f, stiffness = 322.2f), // Folme (0.95, 0.35)
        stateColorSpring = spring(dampingRatio = 0.95f, stiffness = 322.2f),
        revealSpring = spring(dampingRatio = 0.85f, stiffness = 246.7f),
        overDragSpring = spring(dampingRatio = 1.00f, stiffness = 322.2f), // Folme (1.0, 0.35)
        pullStartScale = 0.65f, // MainPanelItemViewHolder exact 0.65 -> 1.0
        pullPivotX = 0.92f, // Top-right shrink morph origin
    )

// ── Zero-Facade Pluggable Surface Renderer Contracts (bound via Dagger @IntoMap Provider<T>) ──

/** Optional [ActivityStarter] in composition scope for keyguard-aware custom skin edit flows. */
val LocalYasActivityStarter = staticCompositionLocalOf<ActivityStarter?> { null }

/**
 * Optional keyguard-aware edit-mode trigger lambda provided to custom QS skin renderers.
 * Invoking it routes custom skin edit requests through [YasQsKeyguardGuard] while leaving
 * `"aosp"` mode completely untouched.
 */
val LocalYasEditModeTrigger = staticCompositionLocalOf<((onGranted: () -> Unit) -> Unit)?> { null }

/**
 * Routes a custom skin Edit Mode request through [YasQsKeyguardGuard], dismissing keyguard via
 * [activityStarter] when available. Strictly a no-op when [qsConfig] is in `"aosp"` mode.
 */
fun requestCustomSkinEditMode(
    qsConfig: YasQsConfig,
    activityStarter: ActivityStarter?,
    onGranted: () -> Unit,
) {
    if (qsConfig.style == YasQsStyles.AOSP || !qsConfig.isCustomSkinActive) return
    YasQsKeyguardGuard.requestEditMode(activityStarter = activityStarter, onGranted = onGranted)
}

/**
 * Returns `true` only when a custom skin is active and [YasQsKeyguardGuard] permits rendering
 * edit mode. Always returns `false` for `"aosp"` mode.
 */
fun canRenderCustomSkinEditMode(
    qsConfig: YasQsConfig,
    isKeyguardShowing: Boolean,
    statusBarState: Int,
): Boolean {
    if (qsConfig.style == YasQsStyles.AOSP || !qsConfig.isCustomSkinActive) return false
    return YasQsKeyguardGuard.canRenderEditMode(isKeyguardShowing, statusBarState)
}

/**
 * Clears active custom skin edit-mode / secondary-sheet state via [YasQsKeyguardGuard].
 * Strictly a no-op when [qsConfig] is in `"aosp"` mode.
 */
fun teardownCustomSkinEditMode(qsConfig: YasQsConfig, onStopEditing: () -> Unit) {
    if (qsConfig.style == YasQsStyles.AOSP || !qsConfig.isCustomSkinActive) return
    YasQsKeyguardGuard.teardownOnKeyguardOrCollapse(onStopEditing)
}

/**
 * Remembers a keyguard-aware Edit Mode trigger lambda for custom QS skins, resolving
 * [LocalYasActivityStarter] from composition scope when [activityStarter] is not passed directly.
 */
@Composable
fun rememberYasEditModeTrigger(
    qsConfig: YasQsConfig,
    activityStarter: ActivityStarter? = LocalYasActivityStarter.current,
): (onGranted: () -> Unit) -> Unit =
    remember(qsConfig.style, activityStarter) {
        { onGranted ->
            requestCustomSkinEditMode(
                qsConfig = qsConfig,
                activityStarter = activityStarter,
                onGranted = onGranted,
            )
        }
    }

/** Stateless pluggable Quick Settings / Control Center renderer. */
interface YasQsRenderer {
    @Composable
    fun Render(
        viewModel: QSFragmentComposeViewModel,
        qsConfig: YasQsConfig,
        scrollState: ScrollState,
        bottomContentPaddingPx: Int,
        modifier: Modifier,
    )
}

/**
 * Invokes [YasQsRenderer.Render] with [LocalYasActivityStarter] and [LocalYasEditModeTrigger]
 * wired through [YasQsKeyguardGuard] without altering [YasQsRenderer.Render]'s signature.
 * Strictly a no-op when [qsConfig] is `"aosp"` so stock AOSP QS stays 100% untouched.
 */
@Composable
fun YasQsRenderer.RenderWithEditGuard(
    viewModel: QSFragmentComposeViewModel,
    qsConfig: YasQsConfig,
    scrollState: ScrollState,
    bottomContentPaddingPx: Int,
    modifier: Modifier = Modifier,
    activityStarter: ActivityStarter? = LocalYasActivityStarter.current,
    onRequestEditMode: ((onGranted: () -> Unit) -> Unit)? = null,
) {
    if (qsConfig.style == YasQsStyles.AOSP || !qsConfig.isCustomSkinActive) return
    val editTrigger =
        onRequestEditMode
            ?: rememberYasEditModeTrigger(qsConfig = qsConfig, activityStarter = activityStarter)
    CompositionLocalProvider(
        LocalYasActivityStarter provides activityStarter,
        LocalYasEditModeTrigger provides editTrigger,
    ) {
        Render(
            viewModel = viewModel,
            qsConfig = qsConfig,
            scrollState = scrollState,
            bottomContentPaddingPx = bottomContentPaddingPx,
            modifier = modifier,
        )
    }
}

/** Stateless pluggable Volume Dialog renderer (zero-relayout fixed MATCH_PARENT host). */
interface YasVolumeRenderer {
    @Composable
    fun Render(
        controller: VolumeDialogController,
        visible: Boolean,
        onLeft: Boolean,
        onUserInteraction: () -> Unit,
        onOpenSettingsAndDismiss: () -> Unit,
        onDismissRequest: () -> Unit,
        onTouchableBoundsChanged: (android.graphics.Rect?) -> Unit,
        modifier: Modifier,
    )
}

/** Stateless pluggable Power Menu renderer. */
interface YasPowerMenuRenderer {
    @Composable
    fun Render(
        callbacks: YasPowerMenuCallbacks,
        modifier: Modifier,
    )
}

/**
 * Immutable snapshot handed to a pluggable [YasLockscreenSkin] chrome overlay.
 * Continuous 120 Hz values (`dozeProgress`, `revealProgress`) are passed as lambdas to
 * [YasLockscreenSkin.RenderChrome] so wake/AOD/drag stays strictly at 0 recompositions.
 */
@Immutable
data class YasLockscreenChromeState(
    val config: YasLockscreenConfig = YasLockscreenConfig.DEFAULT,
    val useLightGlass: Boolean = false,
    val isLocked: Boolean = true,
    val hasUdfps: Boolean = false,
    val udfpsBottomInsetDp: Float = 0f,
    val notificationCount: Int = 0,
    val hasActiveMedia: Boolean = false,
    val flashlightActive: Boolean = false,
)

/** Callbacks forwarded from a pluggable [YasLockscreenSkin] to SystemUI controllers. */
@Immutable
data class YasLockscreenCallbacks(
    val onToggleFlashlight: () -> Unit = {},
    val onLaunchCamera: () -> Unit = {},
    val onRequestUnlock: () -> Unit = {},
    val onExpandNotifications: () -> Unit = {},
)

/**
 * Zero-overhead pluggable Lock Screen chrome renderer (`aosp` -> null map lookup, 0 Compose nodes).
 * Mounted above `KeyguardRootView`'s native Wallpaper + `DepthSubjectView` + `ClockRegistry` stack
 * so AOSP AOD, burn-in, `LightRevealScrim`, and CLO rebases remain untouched.
 */
interface YasLockscreenSkin {
    @Composable
    fun RenderChrome(
        state: YasLockscreenChromeState,
        callbacks: YasLockscreenCallbacks,
        dozeProgress: () -> Float,
        modifier: Modifier,
        bouncerProgress: () -> Float = { 0f },
    )
}

/** Callbacks forwarded from a pluggable [YasBouncerSkin] to AOSP's security controller. */
@Immutable
data class YasBouncerCallbacks(
    val onTouchDown: () -> Unit = {},
    val onDigitPressed: (Char) -> Unit = {},
    val onBackspace: () -> Unit = {},
    val onClearAll: () -> Unit = {},
    val onConfirm: () -> Unit = {},
    val onEmergency: () -> Unit = {},
    val onCancel: () -> Unit = {},
)

/**
 * Zero-overhead pluggable Passcode / Bouncer skin renderer (`aosp` -> null map lookup, 0 nodes).
 */
interface YasBouncerSkin {
    @Composable
    fun RenderBouncer(
        enteredLength: Int,
        expectedLength: Int,
        errorNonce: Int,
        useLightGlass: Boolean,
        callbacks: YasBouncerCallbacks,
        modifier: Modifier,
        showConfirmButton: Boolean = false,
        promptMessage: String? = null,
        appearNonce: Int = 0,
    )
}
