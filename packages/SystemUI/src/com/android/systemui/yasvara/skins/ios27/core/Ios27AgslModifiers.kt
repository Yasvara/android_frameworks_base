/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.core

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import org.yasvara.clocks.Ios27ClockBackdrop

/**
 * Shared zero-GC HWUI AGSL modifiers bridging [Ios27AgslShaderPool] + [Ios27LiveBackdropCapture]
 * with SurfaceFlinger Kaca (`yasGlassRegion` / `ARCH_IOS27_GLASS = 9`).
 */
internal fun Modifier.ios27AgslControlCenterTile(
    cornerRadius: Dp,
    useLightGlass: Boolean = false,
    activeMixProvider: () -> Float = { 0f },
    pressMixProvider: () -> Float = { 0f },
    editPulseProvider: () -> Float = { 0f },
    alphaProvider: () -> Float = { 1f },
    tint: Color = Color.Transparent,
    rimGain: Float = 1.0f,
    forceStandalone: Boolean = false,
): Modifier = composed {
    val density = LocalDensity.current
    val cornerRadiusPx = with(density) { cornerRadius.toPx() }
    val hasKacaCollector = LocalYasBlurRegionCollector.current != null && !forceStandalone
    val handle = remember {
        Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.CONTROL_CENTER_TILE)
    }
    DisposableEffect(handle) {
        onDispose { handle.setShader("uBackdrop", Ios27LiveBackdropCapture.neutralShader) }
    }
    // Only subscribe to live backdrop listener when standalone (kacaPaired tiles rely on SF
    // ARCH_IOS27_GLASS and skip 25x per-gesture state invalidations + 25x inactive shader submits!)
    val liveState = if (!hasKacaCollector) rememberIos27LiveBackdropSnapshot() else null
    var winX by remember { mutableFloatStateOf(0f) }
    var winY by remember { mutableFloatStateOf(0f) }

    this
        .onGloballyPositioned { coords ->
            if (coords.isAttached) {
                val pos = coords.positionInWindow()
                if (pos.x != winX) winX = pos.x
                if (pos.y != winY) winY = pos.y
            }
        }
        .drawBehind {
            val w = size.width
            val h = size.height
            val alpha = alphaProvider().coerceIn(0f, 1f)
            if (w <= 1f || h <= 1f || alpha <= 0.002f) return@drawBehind

            val activeMix = activeMixProvider().coerceIn(0f, 1f)
            val pressMix = pressMixProvider().coerceIn(0f, 1f)
            val editPulse = editPulseProvider().coerceIn(0f, 1f)
            // 120 FPS RenderThread fast-path: when SF Kaca ARCH_IOS27_GLASS already draws this
            // inactive tile's live refractive glass + specular rim, issue 0 HWUI shader draws!
            if (
                hasKacaCollector &&
                    activeMix <= 0.002f &&
                    pressMix <= 0.002f &&
                    editPulse <= 0.002f &&
                    tint.alpha <= 0.002f
            ) {
                return@drawBehind
            }

            val bevelPx = (minOf(w, h) * 0.22f).coerceIn(10f, 64f)
            val binding =
                Ios27LiveBackdropCapture.resolveBackdrop(
                    out = handle.liveBinding,
                    preferLiveDisplay = true,
                    wallpaperSnapshot = Ios27ClockBackdrop.snapshot,
                    liveSnapshot = liveState?.value,
                )

            handle.setShader("uBackdrop", binding.shader)
            handle.setFloat4("uBounds", w, h, cornerRadiusPx, bevelPx)
            handle.setFloat4(
                "uMap",
                winX * binding.scaleX,
                winY * binding.scaleY,
                binding.scaleX,
                binding.scaleY,
            )
            handle.setFloat4(
                "uParams",
                if (useLightGlass) 1f else 0f,
                activeMix,
                alpha,
                if (hasKacaCollector) 1f else 0f,
            )
            handle.setFloat4(
                "uExtra",
                pressMix,
                editPulse,
                rimGain,
                0f,
            )
            handle.setFloat4("uTint", tint.red, tint.green, tint.blue, tint.alpha)

            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRect(0f, 0f, w, h, handle.paint)
            }
        }
}

/**
 * Full-AGSL Apple `ControlSliderRecipe` surface (`k = 1.528665` continuous squircle, color-bleeding
 * glass fill, `ringShadow`, optional `maxLuminance = 0.80` cap for Volume HUD, zero flat `Box`).
 */
internal fun Modifier.ios27AgslControlSlider(
    cornerRadius: Dp,
    progressProvider: () -> Float,
    maxLuminance: Float = 0.94f,
    useLightGlass: Boolean = false,
    alphaProvider: () -> Float = { 1f },
    dragGlowProvider: () -> Float = { 0f },
    overStretchProvider: () -> Float = { 0f },
    isHorizontal: Boolean = false,
    forceStandalone: Boolean = false,
): Modifier = composed {
    val density = LocalDensity.current
    val cornerRadiusPx = with(density) { cornerRadius.toPx() }
    val hasKacaCollector = LocalYasBlurRegionCollector.current != null && !forceStandalone
    val handle = remember {
        Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.CONTROL_SLIDER)
    }
    DisposableEffect(handle) {
        onDispose { handle.setShader("uBackdrop", Ios27LiveBackdropCapture.neutralShader) }
    }
    val liveState = rememberIos27LiveBackdropSnapshot()
    var winX by remember { mutableFloatStateOf(0f) }
    var winY by remember { mutableFloatStateOf(0f) }

    this
        .onGloballyPositioned { coords ->
            if (coords.isAttached) {
                val pos = coords.positionInWindow()
                if (pos.x != winX) winX = pos.x
                if (pos.y != winY) winY = pos.y
            }
        }
        .drawBehind {
            val w = size.width
            val h = size.height
            val alpha = alphaProvider().coerceIn(0f, 1f)
            if (w <= 1f || h <= 1f || alpha <= 0.002f) return@drawBehind

            val bevelPx = (minOf(w, h) * 0.24f).coerceIn(8f, 52f)
            val wallSnap = Ios27ClockBackdrop.snapshot?.takeIf { !it.bitmap.isRecycled }
            val liveSnap = liveState.value?.takeIf { it.isValid }
            // Prefer true 3-pass pre-blurred buffer when live capture isn't active (creamy fill bleed!)
            if (
                liveSnap == null &&
                    wallSnap?.passcodeBlurShader != null &&
                    wallSnap.passcodeBlurWidth > 0 &&
                    wallSnap.passcodeBlurHeight > 0
            ) {
                val sx = wallSnap.passcodeBlurWidth.toFloat() / wallSnap.displayWidth.coerceAtLeast(1)
                val sy = wallSnap.passcodeBlurHeight.toFloat() / wallSnap.displayHeight.coerceAtLeast(1)
                handle.setShader("uBackdrop", wallSnap.passcodeBlurShader!!)
                handle.setFloat4("uBounds", w, h, cornerRadiusPx, bevelPx)
                handle.setFloat4("uMap", winX * sx, winY * sy, sx, sy)
            } else {
                val binding =
                    Ios27LiveBackdropCapture.resolveBackdrop(
                        out = handle.liveBinding,
                        preferLiveDisplay = true,
                        wallpaperSnapshot = wallSnap,
                        liveSnapshot = liveSnap,
                    )
                handle.setShader("uBackdrop", binding.shader)
                handle.setFloat4("uBounds", w, h, cornerRadiusPx, bevelPx)
                handle.setFloat4(
                    "uMap",
                    winX * binding.scaleX,
                    winY * binding.scaleY,
                    binding.scaleX,
                    binding.scaleY,
                )
            }
            handle.setFloat4(
                "uSlider",
                progressProvider().coerceIn(0f, 1f),
                maxLuminance,
                if (useLightGlass) 1f else 0f,
                if (hasKacaCollector) 1f else 0f,
            )
            handle.setFloat4(
                "uParams",
                alpha,
                dragGlowProvider().coerceIn(0f, 1f),
                overStretchProvider().coerceIn(-1f, 1f),
                if (isHorizontal) 1f else 0f,
            )

            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRect(0f, 0f, w, h, handle.paint)
            }
        }
}

/**
 * Full-AGSL Apple `ScrimRecipe` (`blurRadius = 4..6 pt`, BT.709 `faceEffects.ycc`, zero border)
 * for Power Menu slide tracks (`ref/05_power_menu.png`).
 */
internal fun Modifier.ios27AgslPowerScrim(
    cornerRadius: Dp,
    blurRadius: Dp = 14.dp,
    alphaProvider: () -> Float = { 1f },
    shimmerPosProvider: () -> Float = { -0.5f },
    shimmerStrengthProvider: () -> Float = { 0f },
    dimMix: Float = 0.85f,
): Modifier = composed {
    val density = LocalDensity.current
    val cornerRadiusPx = with(density) { cornerRadius.toPx() }
    val blurPx = with(density) { blurRadius.toPx() }
    val handle = remember {
        Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.POWER_SCRIM)
    }
    DisposableEffect(handle) {
        onDispose { handle.setShader("uBackdrop", Ios27LiveBackdropCapture.neutralShader) }
    }
    val liveState = rememberIos27LiveBackdropSnapshot()
    var winX by remember { mutableFloatStateOf(0f) }
    var winY by remember { mutableFloatStateOf(0f) }

    this
        .onGloballyPositioned { coords ->
            if (coords.isAttached) {
                val pos = coords.positionInWindow()
                if (pos.x != winX) winX = pos.x
                if (pos.y != winY) winY = pos.y
            }
        }
        .drawBehind {
            val w = size.width
            val h = size.height
            val alpha = alphaProvider().coerceIn(0f, 1f)
            if (w <= 1f || h <= 1f || alpha <= 0.002f) return@drawBehind

            val binding =
                Ios27LiveBackdropCapture.resolveBackdrop(
                    out = handle.liveBinding,
                    preferLiveDisplay = true,
                    wallpaperSnapshot = Ios27ClockBackdrop.snapshot,
                    liveSnapshot = liveState.value,
                )

            handle.setShader("uBackdrop", binding.shader)
            handle.setFloat4("uBounds", w, h, cornerRadiusPx, blurPx)
            handle.setFloat4(
                "uMap",
                winX * binding.scaleX,
                winY * binding.scaleY,
                binding.scaleX,
                binding.scaleY,
            )
            handle.setFloat4(
                "uParams",
                alpha,
                shimmerPosProvider(),
                shimmerStrengthProvider().coerceIn(0f, 1f),
                dimMix.coerceIn(0f, 1f),
            )

            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRect(0f, 0f, w, h, handle.paint)
            }
        }
}

/**
 * Full-AGSL Apple `coverSheetStatusBarFeatherBlur` (`blurRadius = 3 pt`, variable notch mask
 * `sb_blur_notch`) for Lock Screen / Cover Sheet / Status Bar scroll & pull transitions.
 */
internal fun Modifier.ios27AgslStatusBarFeather(
    strengthProvider: () -> Float,
    blurRadius: Dp = 3.dp,
    useLightGlass: Boolean = false,
    darkScrimAlpha: Float = 0.22f,
): Modifier = composed {
    val density = LocalDensity.current
    val blurPx = with(density) { blurRadius.toPx() }
    val handle = remember {
        Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.STATUS_BAR_FEATHER)
    }
    DisposableEffect(handle) {
        onDispose { handle.setShader("uBackdrop", Ios27LiveBackdropCapture.neutralShader) }
    }
    val liveState = rememberIos27LiveBackdropSnapshot()
    var winX by remember { mutableFloatStateOf(0f) }
    var winY by remember { mutableFloatStateOf(0f) }

    this
        .onGloballyPositioned { coords ->
            if (coords.isAttached) {
                val pos = coords.positionInWindow()
                if (pos.x != winX) winX = pos.x
                if (pos.y != winY) winY = pos.y
            }
        }
        .drawBehind {
            val w = size.width
            val h = size.height
            val strength = strengthProvider().coerceIn(0f, 1f)
            if (w <= 1f || h <= 1f || strength <= 0.002f) return@drawBehind

            val binding =
                Ios27LiveBackdropCapture.resolveBackdrop(
                    out = handle.liveBinding,
                    preferLiveDisplay = false,
                    wallpaperSnapshot = Ios27ClockBackdrop.snapshot,
                    liveSnapshot = liveState.value,
                )

            handle.setShader("uBackdrop", binding.shader)
            handle.setFloat4("uSize", w, h, blurPx, h * 0.55f)
            handle.setFloat4(
                "uMap",
                winX * binding.scaleX,
                winY * binding.scaleY,
                binding.scaleX,
                binding.scaleY,
            )
            handle.setFloat4(
                "uParams",
                strength,
                if (useLightGlass) 1f else 0f,
                darkScrimAlpha.coerceIn(0f, 0.5f),
                0f,
            )

            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRect(0f, 0f, w, h, handle.paint)
            }
        }
}

/**
 * Full-screen silky optical AGSL detail backdrop ([Ios27AgslShaderPool.ShaderKind.PASSCODE_BACKDROP])
 * replacing flat `Color(0x8A080A0F)` scrims in Control Center expanded detail platters.
 */
internal fun Modifier.ios27AgslDetailBackdrop(
    progressProvider: () -> Float = { 1f },
    blurRadius: Dp = 24.dp,
    dimAlpha: Float = 0.62f,
    useLightGlass: Boolean = false,
): Modifier = composed {
    val density = LocalDensity.current
    val blurPx = with(density) { blurRadius.toPx() }
    val handle = remember {
        Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.PASSCODE_BACKDROP)
    }
    DisposableEffect(handle) {
        onDispose { handle.setShader("uBackdrop", Ios27LiveBackdropCapture.neutralShader) }
    }
    val liveState = rememberIos27LiveBackdropSnapshot()

    this.drawBehind {
        val w = size.width
        val h = size.height
        val p = progressProvider().coerceIn(0f, 1f)
        if (w <= 1f || h <= 1f || p <= 0.002f) return@drawBehind

        val wallSnap = Ios27ClockBackdrop.snapshot?.takeIf { !it.bitmap.isRecycled }
        val liveSnap = liveState.value?.takeIf { it.isValid }
        val usePreBlur =
            liveSnap == null &&
                wallSnap?.passcodeBlurShader != null &&
                wallSnap.passcodeBlurWidth > 0 &&
                wallSnap.passcodeBlurHeight > 0
        if (usePreBlur && wallSnap != null) {
            val sx = wallSnap.passcodeBlurWidth.toFloat() / w.coerceAtLeast(1f)
            val sy = wallSnap.passcodeBlurHeight.toFloat() / h.coerceAtLeast(1f)
            handle.setShader("uBackdrop", wallSnap.passcodeBlurShader!!)
            handle.setFloat4("uSize", w, h, blurPx, dimAlpha)
            handle.setFloat4("uMap", 0f, 0f, sx, sy)
            handle.setFloat4("uParams", p, if (useLightGlass) 1f else 0f, p, 1f)
        } else {
            val binding =
                Ios27LiveBackdropCapture.resolveBackdrop(
                    out = handle.liveBinding,
                    preferLiveDisplay = true,
                    wallpaperSnapshot = wallSnap,
                    liveSnapshot = liveSnap,
                )
            handle.setShader("uBackdrop", binding.shader)
            handle.setFloat4("uSize", w, h, blurPx, dimAlpha)
            handle.setFloat4("uMap", 0f, 0f, binding.scaleX, binding.scaleY)
            handle.setFloat4("uParams", p, if (useLightGlass) 1f else 0f, p, 0f)
        }
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawRect(0f, 0f, w, h, handle.paint)
        }
    }
}
