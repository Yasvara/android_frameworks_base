/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs

import android.graphics.Color
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.systemui.yasvara.theme.YasKacaState
import kotlin.math.roundToInt

/**
 * Coordinates Compose rounded glass regions via `ViewRootImpl.createBackgroundBlurDrawable()`.
 *
 * Design invariants (verified via live `atrace` + `dumpsys SurfaceFlinger` on `onyx`):
 * - Harmonizes with `NotificationBackgroundView` & Keyguard affordances inside
 *   `ViewRootImpl.mBlurRegionAggregator` (single atomic `setBlurRegions()` transaction/frame).
 * - NEVER uses frame-draw countdown pruning (Compose caches static tile DisplayLists and skips
 *   re-invoking `drawBehind` on idle frames — pruning by draw-count kills static tiles!).
 * - Instead determines deterministic visibility from:
 *     1. `onGloballyPositioned` + `coords.boundsInWindow(clipBounds = true)` (automatically clips
 *        against `HorizontalPager`, `verticalScroll`, and window bounds -> 0 off-screen ghosts!).
 *     2. Scoped [LocalYasGlassSceneVisible] (strictly partitions QQS vs QS vs Pager pages!).
 *     3. Host visibility & `hostAlpha` (immediately clears all regions when shade closes!).
 * - Diff-checks `(visible, radius, alpha)` per entry so steady frames execute ZERO
 *   `BackgroundBlurDrawable` mutations and ZERO `invalidate()` loops.
 * - Matches `YasKacaState.shadeBlurRadius` so `SkiaRenderEngine` reuses the shade's
 *   `temporaryBlurredImage` pyramid with ZERO extra Dual-Kawase passes.
 */
class YasBlurRegionCollector(
    private val hostView: View,
    private val visibleProvider: () -> Boolean,
    private val hostAlphaProvider: () -> Float,
    private val standaloneRadiusPx: Int = 0,
) {
    internal class GlassEntry(
        val drawable: BackgroundBlurDrawable,
        var sceneVisible: () -> Boolean,
        var itemVisible: () -> Boolean,
        var itemAlpha: () -> Float = { 1f },
        var onScreen: Boolean = false,
        var appliedVisible: Boolean = false,
        var appliedRadius: Int = 0,
        var appliedAlpha: Int = 0,
        val drawVersion: androidx.compose.runtime.MutableIntState = mutableIntStateOf(0),
    )

    private val entries = LinkedHashMap<Any, GlassEntry>(24)
    private var preDrawAttached = false
    private var suppressListenerAttached = false
    private var hadAnyVisibleEntry = false
    private var lastSyncedHostOk = false
    private var dirty = true
    private var generation = 0L

    private val preDrawListener =
        ViewTreeObserver.OnPreDrawListener {
            syncAllEntries()
            true
        }

    private val suppressGlassListener = Runnable {
        if (YasKacaState.suppressShadeGlass) {
            markDirty()
            syncAllEntries()
        }
    }

    private val stateChangeListener = Runnable {
        markDirty()
        syncAllEntries()
    }

    internal fun markDirty() {
        dirty = true
        generation++
    }

    internal fun isHostVisible(): Boolean {
        val suppressed = standaloneRadiusPx <= 0 && YasKacaState.suppressShadeGlass
        return !YasKacaState.blurDisabled &&
            !suppressed &&
            YasKacaState.isGlassSurface &&
            visibleProvider()
    }

    internal fun acquireEntry(
        key: Any,
        sceneVisible: () -> Boolean,
        itemVisible: () -> Boolean,
        itemAlpha: () -> Float,
    ): GlassEntry? {
        entries[key]?.let {
            if (
                it.sceneVisible !== sceneVisible ||
                    it.itemVisible !== itemVisible ||
                    it.itemAlpha !== itemAlpha
            ) {
                it.sceneVisible = sceneVisible
                it.itemVisible = itemVisible
                it.itemAlpha = itemAlpha
                markDirty()
            }
            return it
        }
        val viewRoot = hostView.viewRootImpl ?: return null
        // Register our OnPreDrawListener BEFORE `createBackgroundBlurDrawable()` registers
        // `BackgroundBlurDrawable.Aggregator`'s listener so our visibility/radius updates always
        // run BEFORE Aggregator snapshots `mDrawables` for RenderThread (0-frame lag!).
        ensurePreDrawAttached()
        ensureSuppressListenerAttached()
        val drawable = viewRoot.createBackgroundBlurDrawable()
        // Use null xfermode + transparent color (same as AOSP NotificationBackgroundView) so
        // toggling visibility NEVER punches a 1-frame PorterDuff.Mode.SRC cutout flicker; the
        // shade scrim is already scaled down to ~14% alpha when Kaca is active.
        drawable.setXfermode(null)
        drawable.setColor(Color.TRANSPARENT)
        drawable.setVisible(false, false)
        drawable.setBlurRadius(0)
        val entry =
            GlassEntry(
                drawable = drawable,
                sceneVisible = sceneVisible,
                itemVisible = itemVisible,
                itemAlpha = itemAlpha,
            )
        entries[key] = entry
        markDirty()
        return entry
    }

    internal fun updateOnScreen(key: Any, onScreen: Boolean) {
        val entry = entries[key] ?: return
        if (entry.onScreen != onScreen) {
            entry.onScreen = onScreen
            markDirty()
            syncSingleEntry(entry)
        }
    }

    internal fun syncSingleEntry(entry: GlassEntry) {
        val hostOk = isHostVisible()
        val rawHostAlpha = if (hostOk) hostAlphaProvider() else 0f
        val hostAlpha = if (rawHostAlpha.isFinite()) rawHostAlpha.coerceIn(0f, 1f) else 0f
        val radius = if (hostOk) currentGlassRadius(hostAlpha) else 0
        val rawItemAlpha = entry.itemAlpha()
        val itemAlpha = if (rawItemAlpha.isFinite()) rawItemAlpha.coerceIn(0f, 1f) else 0f
        val effectiveAlpha = (hostAlpha * itemAlpha).coerceIn(0f, 1f)
        val alphaInt = (effectiveAlpha * 255f).roundToInt().coerceIn(0, 255)
        applyEntryState(
            entry = entry,
            show =
                radius > 0 &&
                    alphaInt > 0 &&
                    entry.onScreen &&
                    entry.sceneVisible() &&
                    entry.itemVisible(),
            radius = radius,
            alphaInt = alphaInt,
        )
    }

    fun release(key: Any) {
        val entry = entries.remove(key) ?: return
        applyEntryState(entry, show = false, radius = 0, alphaInt = 0)
        markDirty()
        if (entries.isEmpty()) {
            detachPreDraw()
            detachSuppressListener()
        }
    }

    fun releaseAll() {
        for (entry in entries.values) {
            applyEntryState(entry, show = false, radius = 0, alphaInt = 0)
        }
        entries.clear()
        hadAnyVisibleEntry = false
        markDirty()
        detachPreDraw()
        detachSuppressListener()
    }

    private fun syncAllEntries() {
        if (entries.isEmpty()) {
            detachPreDraw()
            return
        }
        val hostOk = isHostVisible()
        // Fast O(1) exit when shade/host is hidden and already flushed to 0 visible regions:
        // prevents 120 Hz OnPreDrawListener lambda loops during unrelated screen redraws.
        if (!dirty && !hostOk && !lastSyncedHostOk && !hadAnyVisibleEntry) {
            return
        }
        lastSyncedHostOk = hostOk
        val rawHostAlpha = if (hostOk) hostAlphaProvider() else 0f
        val hostAlpha = if (rawHostAlpha.isFinite()) rawHostAlpha.coerceIn(0f, 1f) else 0f
        val radius = if (hostOk) currentGlassRadius(hostAlpha) else 0
        dirty = false

        var anyVisible = false
        for (entry in entries.values) {
            val rawItemAlpha = entry.itemAlpha()
            val itemAlpha = if (rawItemAlpha.isFinite()) rawItemAlpha.coerceIn(0f, 1f) else 0f
            val effectiveAlpha = (hostAlpha * itemAlpha).coerceIn(0f, 1f)
            val alphaInt = (effectiveAlpha * 255f).roundToInt().coerceIn(0, 255)
            val show =
                radius > 0 &&
                    alphaInt > 0 &&
                    entry.onScreen &&
                    entry.sceneVisible() &&
                    entry.itemVisible()
            if (show) anyVisible = true
            applyEntryState(entry, show = show, radius = radius, alphaInt = alphaInt)
        }
        // Single-edge invalidation when transitioning from >=1 visible regions down to 0 so
        // `BackgroundBlurDrawable.Aggregator` is guaranteed to flush `BlurRegion[0]` to SF.
        if (hadAnyVisibleEntry && !anyVisible) {
            hostView.invalidate()
        }
        hadAnyVisibleEntry = anyVisible
    }

    private fun applyEntryState(
        entry: GlassEntry,
        show: Boolean,
        radius: Int,
        alphaInt: Int,
    ) {
        if (show) {
            // Quantize radius (4px step) & alpha (8-step except 0/255 endpoints) so 120 Hz
            // pull/scroll animations don't trigger redundant BackgroundBlurDrawable invalidations
            // and RenderNode re-recordings on all 20+ tiles every 8.3ms frame.
            val radiusChanged =
                !entry.appliedVisible ||
                    radius == 0 ||
                    kotlin.math.abs(entry.appliedRadius - radius) >= 4
            if (radiusChanged && entry.appliedRadius != radius) {
                entry.drawable.setBlurRadius(radius)
                entry.appliedRadius = radius
            }
            val alphaChanged =
                !entry.appliedVisible ||
                    alphaInt == 0 ||
                    alphaInt == 255 ||
                    kotlin.math.abs(entry.appliedAlpha - alphaInt) >= 2
            if (alphaChanged && entry.appliedAlpha != alphaInt) {
                entry.drawable.alpha = alphaInt
                entry.appliedAlpha = alphaInt
            }
            if (!entry.appliedVisible) {
                entry.drawable.setVisible(true, false)
                entry.appliedVisible = true
                // Invalidate only this node's Compose draw phase so `mRenderNode` is recorded into
                // the cached DisplayList (0 recompositions!).
                entry.drawVersion.intValue++
            }
        } else {
            if (entry.appliedVisible) {
                entry.drawable.setVisible(false, false)
                entry.appliedVisible = false
                entry.drawVersion.intValue++
            }
            if (entry.appliedRadius != 0) {
                entry.drawable.setBlurRadius(0)
                entry.appliedRadius = 0
            }
        }
    }

    private fun currentGlassRadius(hostAlpha: Float): Int {
        if (hostAlpha <= 0.01f) return 0
        if (standaloneRadiusPx > 0) {
            return (standaloneRadiusPx * hostAlpha).roundToInt().coerceAtLeast(1)
        }
        val shadeRadius = YasKacaState.shadeBlurRadius
        // When backdrop blur is active, ALWAYS follow shadeBlurRadius strictly monotonically
        // (0 -> 1 -> ... -> 107px) — NEVER flash 48px fallback when shadeRadius is 0 on touch!
        if (YasKacaState.isBackdropActive) {
            return shadeRadius
        }
        // Only when user explicitly disabled backdrop (backdrop=OFF, surface=glass) use 48px.
        return FALLBACK_GLASS_RADIUS_PX
    }

    private fun ensurePreDrawAttached() {
        if (preDrawAttached) return
        val vto = hostView.viewTreeObserver
        if (vto.isAlive) {
            vto.addOnPreDrawListener(preDrawListener)
            preDrawAttached = true
        }
    }

    private fun detachPreDraw() {
        if (!preDrawAttached) return
        val vto = hostView.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(preDrawListener)
        }
        preDrawAttached = false
    }

    private fun ensureSuppressListenerAttached() {
        if (suppressListenerAttached) return
        YasKacaState.addSuppressShadeGlassListener(suppressGlassListener)
        YasKacaState.addStateChangeListener(stateChangeListener)
        suppressListenerAttached = true
    }

    private fun detachSuppressListener() {
        if (!suppressListenerAttached) return
        YasKacaState.removeSuppressShadeGlassListener(suppressGlassListener)
        YasKacaState.removeStateChangeListener(stateChangeListener)
        suppressListenerAttached = false
    }

    private companion object {
        const val FALLBACK_GLASS_RADIUS_PX = 48
    }
}

/** Provides the active [YasBlurRegionCollector] to glass QS cards/sliders/tiles. */
val LocalYasBlurRegionCollector = staticCompositionLocalOf<YasBlurRegionCollector?> { null }

/**
 * Scoped visibility predicate for nested scenes/pages (QQS vs QS, HorizontalPager pages) so
 * `alwaysCompose = true` scenes and `beyondViewportPageCount = 1` pages never leave ghost glass
 * regions without breaking Compose DisplayList caching.
 */
val LocalYasGlassSceneVisible = staticCompositionLocalOf<() -> Boolean> { { true } }

/**
 * Reveal alpha [0..1] for non-shared QS elements (Brightness slider & extra tiles below QQS) so
 * they smoothly fade in with QQS -> QS expansion while the 4 shared QQS tiles stay at 1.0f.
 */
val LocalYasGlassRevealAlpha = staticCompositionLocalOf<() -> Float> { { 1f } }

/**
 * Visibility predicate specifically for the 4 shared QQS tiles inside `QuickSettings` (active ONLY
 * at `Idle(QuickSettings)` because `HighestZIndexContentPicker` places shared tiles in
 * `QuickQuickSettings` during the entire `0 < progress < 1` transition!).
 */
val LocalYasGlassSharedTileVisible = staticCompositionLocalOf<() -> Boolean> { { true } }

/** True on QS Page 0 (where indices 0..3 are shared with QQS), false on Page 1+. */
val LocalYasGlassIsFirstPage = staticCompositionLocalOf { true }

/** Reveal alpha [0..1] for QS FooterActions buttons matching `fractionRange(start = 0.9f)`. */
val LocalYasGlassFooterAlpha = staticCompositionLocalOf<() -> Float> { { 1f } }

/**
 * Installs a [YasBlurRegionCollector] scoped to the host [View] and releases all blur regions when
 * the host leaves composition or [enabled] becomes false.
 */
@Composable
fun YasBlurRegionHost(
    enabled: Boolean,
    visible: () -> Boolean = { true },
    hostAlpha: () -> Float = { 1f },
    standaloneRadiusPx: Int = 0,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        content()
        return
    }
    val view = LocalView.current
    val collector =
        remember(view, standaloneRadiusPx) {
            YasBlurRegionCollector(view, visible, hostAlpha, standaloneRadiusPx)
        }
    DisposableEffect(collector) { onDispose { collector.releaseAll() } }
    CompositionLocalProvider(LocalYasBlurRegionCollector provides collector) { content() }
}

/**
 * Registers this composable's rounded rectangle as a hardware SurfaceFlinger `BlurRegion` via
 * `BackgroundBlurDrawable` so Yasvara Kaca Engine applies per-card Frosted / HyperOS 4 /
 * Superellipse Liquid Glass optics with 0-frame lag, 0 flicker, and 0 recompositions.
 */
@Composable
fun Modifier.yasGlassRegion(
    cornerRadius: Dp,
    visible: () -> Boolean = { true },
    alpha: () -> Float = { 1f },
): Modifier {
    val collector = LocalYasBlurRegionCollector.current ?: return this
    val sceneVisible = LocalYasGlassSceneVisible.current
    val revealAlpha = LocalYasGlassRevealAlpha.current
    val combinedAlpha =
        remember(alpha, revealAlpha) {
            {
                val a = alpha()
                val r = revealAlpha()
                ((if (a.isFinite()) a else 0f) * (if (r.isFinite()) r else 0f)).coerceIn(0f, 1f)
            }
        }
    val instanceKey = remember { Any() }
    val cornerRadiusPx = with(LocalDensity.current) { cornerRadius.toPx() }
    DisposableEffect(collector, instanceKey) { onDispose { collector.release(instanceKey) } }
    return this.onGloballyPositioned { coords ->
            if (!collector.isHostVisible()) return@onGloballyPositioned
            val entry = collector.acquireEntry(instanceKey, sceneVisible, visible, combinedAlpha)
            val wasOnScreen = entry?.onScreen == true
            val onScreen =
                if (coords.isAttached && coords.size.width >= 2 && coords.size.height >= 2) {
                    // `boundsInWindow(clipBounds = true)` intersects against all clipping
                    // ancestors (`HorizontalPager`, `verticalScroll`, window bounds). Use
                    // enter/exit hysteresis (12px in, 2px out) to prevent edge bounce mid-swipe.
                    val clipped = coords.boundsInWindow(clipBounds = true)
                    val threshold = if (wasOnScreen) EXIT_VISIBLE_PX else ENTER_VISIBLE_PX
                    clipped.width >= threshold && clipped.height >= threshold
                } else {
                    false
                }
            if (entry != null) {
                collector.updateOnScreen(instanceKey, onScreen)
            }
        }
        .drawBehind {
            val w = size.width.roundToInt()
            val h = size.height.roundToInt()
            if (w < 2 || h < 2) return@drawBehind
            val nativeCanvas = drawContext.canvas.nativeCanvas
            if (!nativeCanvas.isHardwareAccelerated) return@drawBehind
            val entry =
                collector.acquireEntry(instanceKey, sceneVisible, visible, combinedAlpha)
                    ?: return@drawBehind
            // Subscribe ONLY the draw phase to visibility transitions (0 recompositions, 0 steady
            // frame invalidations) so Compose re-records `mRenderNode` whenever a tile appears/hides.
            @Suppress("UNUSED_VARIABLE") val drawVer = entry.drawVersion.intValue
            if (!entry.appliedVisible && entry.onScreen) {
                collector.syncSingleEntry(entry)
            }
            if (!entry.appliedVisible) return@drawBehind
            val clampedRadius = cornerRadiusPx.coerceIn(0f, minOf(size.width, size.height) * 0.5f)
            entry.drawable.setBounds(0, 0, w, h)
            entry.drawable.setCornerRadius(clampedRadius)
            entry.drawable.draw(nativeCanvas)
        }
}

private const val ENTER_VISIBLE_PX = 12f
private const val EXIT_VISIBLE_PX = 2f
