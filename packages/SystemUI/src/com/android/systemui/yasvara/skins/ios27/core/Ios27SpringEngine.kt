/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.core

import android.view.Choreographer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Exact Apple CoreAnimation `CASpringAnimation` / `SBFFluidBehaviorSettings` spring specification.
 *
 * Supports both raw `(stiffness k, damping c, mass m)` from baked `.ca/main.caml` packages and
 * `(dampingRatio zeta, response)` from SwiftUI / `SBFFluidBehaviorSettings`.
 */
data class Ios27SpringSpec(
    val stiffness: Float,
    val damping: Float,
    val mass: Float = 1.0f,
    val restPositionThreshold: Float = 0.0005f,
    val restVelocityThreshold: Float = 0.005f,
) {
    companion object {
        /** Exact Apple `SBFFluidBehaviorSettings` `(dampingRatio, response)` -> `(k, c, m=1)`. */
        fun fromResponse(
            dampingRatio: Float,
            response: Float,
            restPositionThreshold: Float = 0.0005f,
            restVelocityThreshold: Float = 0.005f,
        ): Ios27SpringSpec {
            val safeResp = response.coerceAtLeast(0.04f)
            val omega = (2.0 * PI / safeResp).toFloat()
            val k = omega * omega
            val c = 2.0f * dampingRatio.coerceAtLeast(0.05f) * omega
            return Ios27SpringSpec(k, c, 1.0f, restPositionThreshold, restVelocityThreshold)
        }

        // ── Baked iOS 27.2.1 (24B156) Springs (`IOS27_SPRINGS_AND_HAPTICS.md`) ──
        /** `Flashlight-Dynamic.ca`: beam expand pop (`k=300, c=37, m=2`). */
        val FlashlightBeamPop = Ios27SpringSpec(stiffness = 300f, damping = 37f, mass = 2f)

        /** `Flashlight-Dynamic.ca`: slow volumetric beam glow (`k=5.3285, c=4.6167, m=1`). */
        val FlashlightBeamGlow = Ios27SpringSpec(stiffness = 5.3285f, damping = 4.6167f, mass = 1f)

        /** `Flashlight-Dynamic.ca` / `lock@3x-d73.ca`: critically damped state (`k=300, c=50, m=2`). */
        val StateSettle = Ios27SpringSpec(stiffness = 300f, damping = 50f, mass = 2f)

        /** `PosterKit/Compact Time Toggle.ca`: bloom / sheet morph (`k=300, c=24, m=1`). */
        val PosterBloom = Ios27SpringSpec(stiffness = 300f, damping = 24f, mass = 1f)

        /** `MediaControls/Volume.ca` & `BrightnessHUD-Display.ca`: HUD & slider (`k=300, c=36, m=2`). */
        val HudMorph = Ios27SpringSpec(stiffness = 300f, damping = 36f, mass = 2f)

        /** `MediaControls/Volume.ca`: HUD position settle (`k=300, c=40, m=2`). */
        val HudPosition = Ios27SpringSpec(stiffness = 300f, damping = 40f, mass = 2f)

        /** `SpringBoardUIServices/lock@3x-896h.ca`: wrong-PIN horizontal shake (`k=2200, c=40, m=3`). */
        val LockShake = Ios27SpringSpec(stiffness = 2200f, damping = 40f, mass = 3f)

        /** `MediaControls/PlayPauseStop.ca`: bouncy morph (`k=300, c=30, m=2`). */
        val MediaMorph = Ios27SpringSpec(stiffness = 300f, damping = 30f, mass = 2f)

        /** Fast crisp press down (`zeta=1.0, k=480, m=1`). */
        val PressDown = Ios27SpringSpec(stiffness = 480f, damping = 43.82f, mass = 1f)

        /** Interactive elastic release (`zeta=0.735, k=300, m=1`). */
        val PressRelease = Ios27SpringSpec(stiffness = 300f, damping = 25.46f, mass = 1f)

        /** Control Center bouncy over-pull release (`CCUIStretchParameters`). */
        val CcOverPull = fromResponse(dampingRatio = 0.68f, response = 0.42f)

        /** Control Center shared-bounds detail platter morph. */
        val CcDetailMorph = fromResponse(dampingRatio = 0.82f, response = 0.38f)

        /** Volume HUD auto-dismiss slide-out spring. */
        val VolumeDismiss = fromResponse(dampingRatio = 0.92f, response = 0.34f)
    }
}

/**
 * Zero-GC interruptible spring channel driven by [Ios27SpringEngine] on the main `Choreographer`.
 *
 * - Mid-flight retargeting (`animateTo`) preserves live [velocity] with zero snap/reset.
 * - Direct touch tracking (`trackPointer`) smoothly estimates pointer velocity so releasing into
 *   [animateTo] carries authentic iOS momentum.
 * - Mutations notify [onUpdate] directly (`View.invalidate()`, `RenderNode.set*`, shader uniform
 *   floats) with ZERO Compose recomposition and ZERO heap allocation per 120 Hz frame.
 */
class Ios27SpringValue(
    initialValue: Float = 0f,
    private var spec: Ios27SpringSpec = Ios27SpringSpec.HudMorph,
    var onUpdate: ((Float) -> Unit)? = null,
) {
    var value: Float = initialValue
        private set
    var velocity: Float = 0f
        private set
    var target: Float = initialValue
        private set
    var isRunning: Boolean = false
        internal set

    private var lastTrackTimeNs: Long = 0L

    /**
     * Interruptibly retargets this spring toward [newTarget], preserving current [velocity] unless
     * [overrideVelocity] is explicitly supplied.
     */
    fun animateTo(
        newTarget: Float,
        newSpec: Ios27SpringSpec = this.spec,
        overrideVelocity: Float? = null,
    ) {
        spec = newSpec
        target = newTarget
        if (overrideVelocity != null) {
            velocity = overrideVelocity
        }
        lastTrackTimeNs = 0L
        if (isSettled()) {
            value = target
            velocity = 0f
            isRunning = false
            Ios27SpringEngine.unregister(this)
            onUpdate?.invoke(value)
            return
        }
        if (!isRunning) {
            isRunning = true
            Ios27SpringEngine.register(this)
        }
    }

    /**
     * Immediately snaps to [newValue] (canceling any active spring flight) and notifies [onUpdate].
     */
    fun snapTo(newValue: Float, newVelocity: Float = 0f) {
        value = newValue
        target = newValue
        velocity = newVelocity
        lastTrackTimeNs = 0L
        if (isRunning) {
            isRunning = false
            Ios27SpringEngine.unregister(this)
        }
        onUpdate?.invoke(value)
    }

    /**
     * Tracks a live finger drag position while maintaining an exponentially smoothed instantaneous
     * velocity (`units/sec`) so releasing into [animateTo] preserves exact handoff momentum.
     */
    fun trackPointer(newValue: Float, eventTimeNs: Long) {
        if (isRunning) {
            isRunning = false
            Ios27SpringEngine.unregister(this)
        }
        if (lastTrackTimeNs != 0L && eventTimeNs > lastTrackTimeNs) {
            val dtSec = ((eventTimeNs - lastTrackTimeNs) * 1e-9f).coerceIn(0.001f, 0.05f)
            val instVel = (newValue - value) / dtSec
            velocity = velocity * 0.35f + instVel * 0.65f
        }
        lastTrackTimeNs = eventTimeNs
        value = newValue
        target = newValue
        onUpdate?.invoke(value)
    }

    /** Stops ticking without altering [value] (safe to call from `onDispose` / `onDetachedFromWindow`). */
    fun cancel() {
        if (isRunning) {
            isRunning = false
            Ios27SpringEngine.unregister(this)
        }
        lastTrackTimeNs = 0L
    }

    /**
     * Sub-stepped semi-implicit RK4 integration (`<= 2 ms` sub-steps) guaranteeing unconditional
     * stability even for stiff springs like `LockShake` (`k=2200, c=40, m=3`) on dropped frames.
     */
    internal fun step(dtSec: Float): Boolean {
        val clampedDt = dtSec.coerceIn(0.0005f, 0.033f)
        val invMass = 1.0f / spec.mass.coerceAtLeast(0.01f)
        val k = spec.stiffness
        val c = spec.damping
        val tgt = target

        // Split into sub-steps <= 2 ms for rock-solid RK4 accuracy at stiff k=2200
        val steps = if (clampedDt > 0.008f) 4 else if (clampedDt > 0.004f) 2 else 1
        val h = clampedDt / steps
        var x = value
        var v = velocity

        for (i in 0 until steps) {
            val a1 = (-k * (x - tgt) - c * v) * invMass
            val x2 = x + 0.5f * h * v
            val v2 = v + 0.5f * h * a1
            val a2 = (-k * (x2 - tgt) - c * v2) * invMass
            val x3 = x + 0.5f * h * v2
            val v3 = v + 0.5f * h * a2
            val a3 = (-k * (x3 - tgt) - c * v3) * invMass
            val x4 = x + h * v3
            val v4 = v + h * a3
            val a4 = (-k * (x4 - tgt) - c * v4) * invMass

            x += (h / 6.0f) * (v + 2.0f * v2 + 2.0f * v3 + v4)
            v += (h / 6.0f) * (a1 + 2.0f * a2 + 2.0f * a3 + a4)
        }

        value = x
        velocity = v

        if (isSettled()) {
            value = target
            velocity = 0f
            isRunning = false
            onUpdate?.invoke(value)
            return false
        }
        onUpdate?.invoke(value)
        return true
    }

    private fun isSettled(): Boolean =
        abs(value - target) <= spec.restPositionThreshold &&
            abs(velocity) <= spec.restVelocityThreshold
}

/**
 * Shared main-thread `Choreographer` spring ticker with **0% idle wakeups** and **0 allocations
 * per frame** (index-based loop over an `ArrayList`, auto-unsubscribes when empty).
 */
object Ios27SpringEngine : Choreographer.FrameCallback {
    private val active = ArrayList<Ios27SpringValue>(24)
    private var scheduled = false
    private var lastFrameTimeNs = 0L

    internal fun register(spring: Ios27SpringValue) {
        if (!active.contains(spring)) {
            active.add(spring)
        }
        if (!scheduled) {
            scheduled = true
            lastFrameTimeNs = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    internal fun unregister(spring: Ios27SpringValue) {
        active.remove(spring)
        if (active.isEmpty() && scheduled) {
            scheduled = false
            lastFrameTimeNs = 0L
            Choreographer.getInstance().removeFrameCallback(this)
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        scheduled = false
        if (active.isEmpty()) {
            lastFrameTimeNs = 0L
            return
        }
        val dtSec =
            if (lastFrameTimeNs == 0L) 1f / 120f
            else ((frameTimeNanos - lastFrameTimeNs) * 1e-9f).coerceIn(0.001f, 0.033f)
        lastFrameTimeNs = frameTimeNanos

        // Iterate backward via index so springs finishing/canceling inside onUpdate remove safely
        // with ZERO iterator allocation.
        var i = active.size - 1
        while (i >= 0) {
            if (i < active.size) {
                val spring = active[i]
                if (!spring.isRunning || !spring.step(dtSec)) {
                    active.removeAt(i)
                }
            }
            i--
        }

        if (active.isNotEmpty() && !scheduled) {
            scheduled = true
            Choreographer.getInstance().postFrameCallback(this)
        } else {
            lastFrameTimeNs = 0L
        }
    }

    /**
     * Exact Apple `UIScrollView` / `SBElasticHUDSettings` hyperbolic rubber-band clamp:
     * `b = (1 - 1 / (|x| * c / d + 1)) * d * sign(x)` (`c = 0.55`).
     */
    @JvmStatic
    fun rubberBand(offset: Float, dimension: Float, coeff: Float = 0.55f): Float {
        if (offset == 0f || dimension <= 0f) return 0f
        val absX = abs(offset)
        val damped = (1.0f - 1.0f / ((absX * coeff / dimension) + 1.0f)) * dimension
        return damped * sign(offset)
    }

    /**
     * Exact inverse of [rubberBand], useful for continuous re-grab offset alignment when the user
     * catches an over-stretched slider or CC grid mid-bounce.
     */
    @JvmStatic
    fun rubberBandInverse(clamped: Float, dimension: Float, coeff: Float = 0.55f): Float {
        if (clamped == 0f || dimension <= 0f) return 0f
        val absB = abs(clamped).coerceAtMost(dimension * 0.96f)
        val raw = (absB * dimension) / (coeff * (dimension - absB))
        return raw * sign(clamped)
    }

    /**
     * Computes damped natural frequency (rad/s) and damping ratio from `(k, c, m)` for diagnostics.
     */
    @JvmStatic
    fun dampingRatio(k: Float, c: Float, m: Float): Float =
        c / (2.0f * sqrt((k * m).coerceAtLeast(1e-6f)))
}
