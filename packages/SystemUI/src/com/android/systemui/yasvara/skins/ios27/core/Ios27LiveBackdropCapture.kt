/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.core

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.SurfaceControl
import android.view.View
import android.view.WindowManagerGlobal
import android.window.ScreenCapture.ScreenCaptureParams.FLAG_STATUS_BAR
import android.window.ScreenCaptureInternal
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import org.yasvara.clocks.Ios27ClockBackdrop
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-CPU-readback 1-shot live display capture engine for iOS 27 Liquid Glass surfaces.
 *
 * Triggered asynchronously on `ACTION_DOWN` (Cover Sheet curtain pull, Control Center pull,
 * Passcode Bouncer reveal, Power Menu entry) so every HWUI AGSL shader receives the live screen
 * underneath (`HardwareBuffer` -> `Bitmap.wrapHardwareBuffer` -> `BitmapShader`) from `p = 0.00`
 * to `p = 1.00` without blocking the main thread or copying pixels to CPU memory.
 *
 * Lifecycle safety:
 * - Retired `HardwareBuffer` / `Bitmap` pairs are deferred-released after `160 ms` (> 16 frames
 *   at 120 Hz) on the main handler so RenderThread/Skia never samples a closed buffer.
 * - Always exposes a valid non-null [neutralShader] fallback for the initial ~3 ms race window
 *   before the first capture resolves or when a `FLAG_SECURE` window blocks readback, ensuring
 *   callers NEVER need a 2D Kotlin fallback path.
 */
object Ios27LiveBackdropCapture {
    private const val TAG = "Ios27LiveBackdrop"
    private const val RETIRE_DELAY_MS = 160L
    private const val IDLE_RELEASE_MS = 2_000L
    private const val DEFAULT_COOLDOWN_MS = 110L
    // Full native 1.0x display resolution (1280x2772 on Snapdragon 8s Gen 4 / onyx) via zero-CPU
    // HardwareBuffer wrap so all AGSL Liquid Glass optics & bevel caustics stay razor sharp!
    private const val DEFAULT_FRAME_SCALE = 1.0f

    class Snapshot(
        val hardwareBuffer: HardwareBuffer,
        val bitmap: Bitmap,
        val shader: BitmapShader,
        val width: Int,
        val height: Int,
        val displayWidth: Int,
        val displayHeight: Int,
        val capturedAtMs: Long,
        val generation: Long,
    ) {
        @Volatile
        var released: Boolean = false
            internal set

        val isValid: Boolean
            get() = !released && !bitmap.isRecycled && !hardwareBuffer.isClosed
    }

    /**
     * Caller-owned mutable struct populated by [resolveBackdrop] with ZERO per-frame allocations.
     */
    class BackdropBinding {
        var shader: Shader = neutralShader
        var scaleX: Float = 1f
        var scaleY: Float = 1f
        var displayWidth: Int = 1
        var displayHeight: Int = 1
        var isLiveDisplay: Boolean = false
        var isWallpaper: Boolean = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val idleReleaseRunnable = Runnable {
        if (listeners.isEmpty()) clear()
    }
    private val captureExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Ios27LiveBackdrop").apply { isDaemon = true }
        }
    private val inFlight = AtomicBoolean(false)
    private val generationSeq = AtomicLong(0L)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var lastCaptureAttemptMs: Long = 0L

    @Volatile
    var current: Snapshot? = null
        private set

    /**
     * Pre-allocated 2x2 dark translucent neutral shader so AGSL `uniform shader` bindings are
     * guaranteed non-null even in the rare first-frame race or `FLAG_SECURE` redaction case.
     */
    val neutralShader: BitmapShader by lazy {
        val bmp = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(20, 22, 28))
        BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
        mainHandler.removeCallbacks(idleReleaseRunnable)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
        if (listeners.isEmpty() && current != null) {
            mainHandler.removeCallbacks(idleReleaseRunnable)
            mainHandler.postDelayed(idleReleaseRunnable, IDLE_RELEASE_MS)
        }
    }

    /**
     * Releases the cached live display `HardwareBuffer` after [RETIRE_DELAY_MS] so idle SystemUI
     * does not pin a full-resolution GPU surface when no iOS 27 glass overlay is mounted.
     */
    @JvmStatic
    fun clear() {
        mainHandler.post {
            mainHandler.removeCallbacks(idleReleaseRunnable)
            val prev = current ?: return@post
            current = null
            for (listener in listeners) {
                listener.invoke()
            }
            mainHandler.postDelayed({ retireSnapshot(prev) }, RETIRE_DELAY_MS)
        }
    }

    /**
     * Convenience entry point callable from Java (`NotificationPanelViewController`, etc.) on
     * `ACTION_DOWN`. Resolves the host view's `SurfaceControl` so the shade/overlay window itself
     * is excluded from the live capture behind it.
     */
    @JvmStatic
    @JvmOverloads
    fun captureOnGestureStart(
        hostView: View?,
        displayId: Int = Display.DEFAULT_DISPLAY,
        frameScale: Float = DEFAULT_FRAME_SCALE,
        force: Boolean = false,
    ) {
        val excludeSc =
            runCatching { hostView?.viewRootImpl?.surfaceControl }
                .getOrNull()
                ?.takeIf { it.isValid }
        val dispW =
            hostView?.display?.mode?.physicalWidth
                ?: hostView?.resources?.displayMetrics?.widthPixels
                ?: 1280
        val dispH =
            hostView?.display?.mode?.physicalHeight
                ?: hostView?.resources?.displayMetrics?.heightPixels
                ?: 2772
        captureAsync(
            displayId = displayId,
            excludeLayer = excludeSc,
            displayWidthHint = dispW,
            displayHeightHint = dispH,
            frameScale = frameScale,
            force = force,
        )
    }

    @JvmStatic
    @JvmOverloads
    fun captureAsync(
        displayId: Int = Display.DEFAULT_DISPLAY,
        excludeLayer: SurfaceControl? = null,
        displayWidthHint: Int = 1280,
        displayHeightHint: Int = 2772,
        frameScale: Float = DEFAULT_FRAME_SCALE,
        force: Boolean = false,
    ) {
        val now = SystemClock.uptimeMillis()
        if (!force && (now - lastCaptureAttemptMs) < DEFAULT_COOLDOWN_MS && current?.isValid == true) {
            return
        }
        if (!inFlight.compareAndSet(false, true)) {
            return
        }
        lastCaptureAttemptMs = now
        val safeScale = frameScale.coerceIn(0.25f, 1.0f)

        captureExecutor.execute {
            try {
                val wm = WindowManagerGlobal.getWindowManagerService()
                if (wm == null) {
                    Log.w(TAG, "captureAsync skipped: IWindowManager unavailable")
                    return@execute
                }
                val builder =
                    ScreenCaptureInternal.CaptureArgs.Builder()
                        .setFrameScale(safeScale)
                        .setExclusionMask(FLAG_STATUS_BAR)
                        .setPreserveDisplayColors(false)

                if (excludeLayer != null && excludeLayer.isValid) {
                    builder.setExcludeLayers(arrayOf(excludeLayer))
                }
                val captureArgs = builder.build()
                val syncListener = ScreenCaptureInternal.createSyncCaptureListener()
                wm.captureDisplay(displayId, captureArgs, syncListener)
                val shb = syncListener.getBuffer() ?: return@execute
                val hb = shb.hardwareBuffer ?: return@execute
                val cs = shb.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)

                // Zero-CPU-readback GPU HardwareBuffer wrap directly into a BitmapShader.
                val hwBitmap = Bitmap.wrapHardwareBuffer(hb, cs)
                if (hwBitmap == null) {
                    hb.close()
                    return@execute
                }
                val snap =
                    try {
                        val shader =
                            BitmapShader(hwBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                        val w = hwBitmap.width.coerceAtLeast(1)
                        val h = hwBitmap.height.coerceAtLeast(1)
                        val dispW =
                            if (displayWidthHint > 0) displayWidthHint
                            else (w / safeScale).toInt().coerceAtLeast(w)
                        val dispH =
                            if (displayHeightHint > 0) displayHeightHint
                            else (h / safeScale).toInt().coerceAtLeast(h)
                        Snapshot(
                            hardwareBuffer = hb,
                            bitmap = hwBitmap,
                            shader = shader,
                            width = w,
                            height = h,
                            displayWidth = dispW,
                            displayHeight = dispH,
                            capturedAtMs = SystemClock.uptimeMillis(),
                            generation = generationSeq.incrementAndGet(),
                        )
                    } catch (t: Throwable) {
                        runCatching { hwBitmap.recycle() }
                        runCatching { hb.close() }
                        throw t
                    }
                installSnapshotOnMain(snap)
            } catch (t: Throwable) {
                Log.w(TAG, "captureAsync failed (falling back to cached/wallpaper shader): ${t.message}")
            } finally {
                inFlight.set(false)
            }
        }
    }

    private fun installSnapshotOnMain(next: Snapshot) {
        mainHandler.post {
            mainHandler.removeCallbacks(idleReleaseRunnable)
            val prev = current
            current = next
            for (listener in listeners) {
                listener.invoke()
            }
            if (prev != null && prev !== next) {
                mainHandler.postDelayed({ retireSnapshot(prev) }, RETIRE_DELAY_MS)
            }
            if (listeners.isEmpty()) {
                mainHandler.postDelayed(idleReleaseRunnable, IDLE_RELEASE_MS)
            }
        }
    }

    private fun retireSnapshot(old: Snapshot) {
        if (old === current || old.released) return
        old.released = true
        runCatching {
            if (!old.bitmap.isRecycled) {
                old.bitmap.recycle()
            }
        }
        runCatching {
            if (!old.hardwareBuffer.isClosed) {
                old.hardwareBuffer.close()
            }
        }
    }

    /**
     * Populates [out] with the best available GPU shader with ZERO heap allocations:
     * 1. Live captured `HardwareBuffer` (`current`) when [preferLiveDisplay] is true and valid.
     * 2. Lock Screen wallpaper `Ios27ClockBackdrop.Snapshot` when available.
     * 3. Live captured `HardwareBuffer` if wallpaper is absent.
     * 4. Pre-allocated [neutralShader] (never null).
     */
    fun resolveBackdrop(
        out: BackdropBinding,
        preferLiveDisplay: Boolean,
        wallpaperSnapshot: Ios27ClockBackdrop.Snapshot? = Ios27ClockBackdrop.snapshot,
        liveSnapshot: Snapshot? = current,
    ): BackdropBinding {
        val live = liveSnapshot?.takeIf { it.isValid }
        val wall = wallpaperSnapshot?.takeIf { !it.bitmap.isRecycled }

        if (preferLiveDisplay && live != null) {
            out.shader = live.shader
            out.displayWidth = live.displayWidth.coerceAtLeast(1)
            out.displayHeight = live.displayHeight.coerceAtLeast(1)
            out.scaleX = live.width.toFloat() / out.displayWidth
            out.scaleY = live.height.toFloat() / out.displayHeight
            out.isLiveDisplay = true
            out.isWallpaper = false
            return out
        }
        if (wall != null) {
            out.shader = wall.shader
            out.displayWidth = wall.displayWidth.coerceAtLeast(1)
            out.displayHeight = wall.displayHeight.coerceAtLeast(1)
            out.scaleX = wall.width.toFloat() / out.displayWidth
            out.scaleY = wall.height.toFloat() / out.displayHeight
            out.isLiveDisplay = false
            out.isWallpaper = true
            return out
        }
        if (live != null) {
            out.shader = live.shader
            out.displayWidth = live.displayWidth.coerceAtLeast(1)
            out.displayHeight = live.displayHeight.coerceAtLeast(1)
            out.scaleX = live.width.toFloat() / out.displayWidth
            out.scaleY = live.height.toFloat() / out.displayHeight
            out.isLiveDisplay = true
            out.isWallpaper = false
            return out
        }
        out.shader = neutralShader
        out.displayWidth = 1
        out.displayHeight = 1
        out.scaleX = 0f
        out.scaleY = 0f
        out.isLiveDisplay = false
        out.isWallpaper = false
        return out
    }
}

/**
 * Observes [Ios27LiveBackdropCapture.current] without triggering recomposition when callers read
 * [State.value] strictly inside `Modifier.drawBehind` or native `View.onDraw`.
 */
@Composable
internal fun rememberIos27LiveBackdropSnapshot(): State<Ios27LiveBackdropCapture.Snapshot?> {
    val state = remember { mutableStateOf(Ios27LiveBackdropCapture.current) }
    DisposableEffect(Unit) {
        val listener: () -> Unit = { state.value = Ios27LiveBackdropCapture.current }
        Ios27LiveBackdropCapture.addListener(listener)
        state.value = Ios27LiveBackdropCapture.current
        onDispose { Ios27LiveBackdropCapture.removeListener(listener) }
    }
    return state
}
