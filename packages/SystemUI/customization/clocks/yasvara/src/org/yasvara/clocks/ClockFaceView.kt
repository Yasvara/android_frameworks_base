/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.yasvara.clocks

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderEffect
import android.graphics.Shader
import android.view.View
import android.view.animation.PathInterpolator
import com.android.systemui.plugins.keyguard.ui.clocks.ThemeConfig
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import org.json.JSONObject
import org.yasvara.clocks.designs.BubbleDesign
import org.yasvara.clocks.designs.GlassStretchDesign
import org.yasvara.clocks.designs.Ios27GlassClockDesign

/** Draws one face of a [ClockDesign]: the large one, or the small one above notifications. */
@SuppressLint("ViewConstructor")
class ClockFaceView(
    context: Context,
    val design: ClockDesign,
    private val isLarge: Boolean,
    style: ClockStyle,
) : View(context) {
    var style: ClockStyle = style
        set(value) {
            if (field == value) return
            field = value
            updateColors()
            requestLayout()
        }

    var theme = ThemeConfig(isDarkTheme = true, seedColor = null)
        set(value) {
            field = value
            updateColors()
        }

    /** The base text size SystemUI gives the face; faces scale from it. */
    var fontSizePx: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    private var visualDoze = 0f
    private var dozeAnimator: ValueAnimator? = null
    private var baseRenderEffect: RenderEffect? = null
    private var isApplyingMorphBlur = false
    private var lastAppliedBlurSteps = -1

    var doze = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            val delta = abs(clamped - visualDoze)
            if (delta > 0.45f && isAttachedToWindow && width > 0) {
                dozeAnimator?.cancel()
                dozeAnimator =
                    ValueAnimator.ofFloat(visualDoze, clamped).apply {
                        duration = DOZE_MORPH_MS
                        interpolator = EMPHASIZED
                        addUpdateListener {
                            visualDoze = (it.animatedValue as Float).coerceIn(0f, 1f)
                            updateMorphRenderEffect()
                            invalidate()
                        }
                        start()
                    }
            } else {
                dozeAnimator?.cancel()
                visualDoze = clamped
                updateMorphRenderEffect()
                invalidate()
            }
        }

    /** Optional secondary clock face used in AOD for smooth continuous cross-morphing. */
    var aodDesign: ClockDesign? = null
        set(value) {
            if (field === value) return
            field = value
            updateMorphRenderEffect()
            requestLayout()
            invalidate()
        }

    /** Per-instance AOD clock face ID override (e.g. from Studio preview drafts). */
    var aodClockFaceOverride: String? = null
        set(value) {
            if (field == value) return
            field = value
            aodDesign = resolveDesignByName(value)
            updateMorphRenderEffect()
            requestLayout()
            invalidate()
        }

    /** Per-instance AOD morph override (e.g. from Studio preview drafts). */
    var aodMorphOverride: String? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** Optional per-component awake color override (`0` = follow wallpaper/theme accent). */
    var customColorOverride: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private var dynamicScaleX = 1f
    private var dynamicScaleY = 1f
    private var dynamicReflow = false
    private var clockEffect = "solid"
    private var lastMaxWidth = 0
    private var lastMaxHeight = 0

    /**
     * Remainder scale factor when the user scales a dynamic-reflow clock larger than the available
     * layout box so corner/edge resizing NEVER hits a 0px deadzone at `maxWidth`.
     */
    var dynamicOverflowScaleX: Float = 1f
        private set
    var dynamicOverflowScaleY: Float = 1f
        private set

    val isDynamicReflow: Boolean
        get() = dynamicReflow

    /**
     * Applies continuous Studio transform/effect directly inside the clock view so `dynamic`
     * resize reflows variable fonts, dot grids, and liquid-glass numerals cleanly without
     * squashing strokes or turning circles into ovals.
     */
    fun setDynamicTransform(sx: Float, sy: Float, dynamic: Boolean, effect: String) {
        val clampedX = if (isLarge) sx.coerceIn(0.35f, 3.0f) else sx.coerceIn(0.35f, 3.0f)
        val clampedY = if (isLarge) sy.coerceIn(0.35f, 4.6f) else sy.coerceIn(0.35f, 4.6f)
        val eff = effect.ifBlank { "solid" }
        if (
            dynamicScaleX == clampedX &&
                dynamicScaleY == clampedY &&
                dynamicReflow == dynamic &&
                clockEffect == eff
        ) {
            return
        }
        val layoutChanged =
            dynamicReflow != dynamic ||
                (dynamic && (dynamicScaleX != clampedX || dynamicScaleY != clampedY))
        dynamicScaleX = clampedX
        dynamicScaleY = clampedY
        dynamicReflow = dynamic
        clockEffect = eff
        recomputeOverflowScale(
            maxWidth = if (lastMaxWidth > 0) lastMaxWidth else resources.displayMetrics.widthPixels,
            maxHeight = if (lastMaxHeight > 0) lastMaxHeight else resources.displayMetrics.heightPixels,
        )
        if (layoutChanged) requestLayout()
        invalidate()
    }

    /** Expected small clock height in px, honoring design scale & dynamic resize. */
    fun expectedSmallHeightPx(): Int {
        val base = smallHeight().toFloat()
        val mult = if (dynamicReflow) dynamicScaleY.coerceIn(0.55f, 1.8f) else 1f
        return (base * mult).toInt().coerceAtLeast(1)
    }

    private var colors = ClockColors.resolve(context, theme, style)
    private var time: ClockTime? = null
    private var previous: ClockTime? = null
    private var change = 1f
    private val density = resources.displayMetrics.density
    private val scratchScreenLoc = IntArray(2)
    private val backdropListener: () -> Unit = { postInvalidateOnAnimation() }

    private val changeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = CHANGE_MS
        interpolator = EMPHASIZED
        addUpdateListener {
            change = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    /** Shows [now]; a new minute animates in faces that animate it, unless on the always-on display. */
    fun setTime(now: ClockTime) {
        val last = time
        time = now
        contentDescription = now.timeText
        val newMinute = last != null && (last.minute != now.minute || last.hour24 != now.hour24)
        if (newMinute && doze < 0.5f && isAttachedToWindow) {
            previous = last
            changeAnimator.start()
        } else if (last == null || last.timeText != now.timeText) {
            changeAnimator.cancel()
            change = 1f
        }
        if (last == null || last.timeText != now.timeText) requestLayout()
        invalidate()
    }

    /** A short pulse, when the device starts charging. */
    fun pulse() {
        if (doze >= 0.5f) return
        animate().cancel()
        animate().scaleX(1.04f).scaleY(1.04f).setDuration(PULSE_MS).withEndAction {
            animate().scaleX(1f).scaleY(1f).setDuration(PULSE_MS).start()
        }.start()
    }

    private fun updateColors() {
        colors = ClockColors.resolve(context, theme, style)
        invalidate()
    }

    override fun setRenderEffect(renderEffect: RenderEffect?) {
        if (!isApplyingMorphBlur) {
            baseRenderEffect = renderEffect
        }
        super.setRenderEffect(renderEffect)
    }

    /**
     * Liquid Optical Morph blur bridge: applies a temporary hardware Gaussian blur strictly while
     * cross-morphing between two DIFFERENT clock faces (`0.02 < smooth < 0.98`), and restores
     * [baseRenderEffect] cleanly at rest (`0f` and `1f`) for zero idle/AOD battery overhead.
     */
    private fun updateMorphRenderEffect() {
        val altAod = resolveEffectiveAodDesign()
        val t = visualDoze.coerceIn(0f, 1f)
        val smooth = t * t * (3f - 2f * t)
        val blurPx =
            if (altAod != null && smooth > 0.02f && smooth < 0.98f) {
                (sin(PI * smooth).toFloat() * 8.0f * density).coerceAtLeast(0f)
            } else {
                0f
            }
        val steps = (blurPx * 2f).roundToInt()
        if (steps == lastAppliedBlurSteps) return
        lastAppliedBlurSteps = steps
        val effect =
            if (steps > 0) {
                val r = steps * 0.5f
                val blur = RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
                baseRenderEffect?.let { RenderEffect.createChainEffect(blur, it) } ?: blur
            } else {
                baseRenderEffect
            }
        isApplyingMorphBlur = true
        try {
            super.setRenderEffect(effect)
        } finally {
            isApplyingMorphBlur = false
        }
    }

    private fun circleAspectCompensation(): Pair<Float, Float> {
        val sx = abs(scaleX).coerceAtLeast(0.05f)
        val sy = abs(scaleY).coerceAtLeast(0.05f)
        val ratio = sy / sx
        if (abs(ratio - 1f) <= 0.04f) return 1f to 1f
        return if (sy > sx) (1f to (sx / sy)) else ((sy / sx) to 1f)
    }

    private fun frame(): ClockFrame? {
        val now = time ?: return null
        val customAodColor = globalAodAccentColor
        val aod = if (customAodColor != 0) customAodColor else theme.getAodColor(context)
        val morph = aodMorphOverride ?: globalAodMorph
        val effectiveStyle =
            when (morph) {
                "outline" -> style.copy(aod = AodLook.OUTLINE)
                "thin" -> style.copy(aod = AodLook.THIN)
                "fade",
                "scale_glide" -> style.copy(aod = AodLook.SAME)
                else -> style
            }
        val baseColors =
            if (customColorOverride != 0) {
                ClockColors.fromCustomColor(customColorOverride)
            } else {
                colors
            }
        return ClockFrame(
            now,
            previous,
            change,
            effectiveStyle,
            baseColors.dozed(visualDoze, aod),
            visualDoze,
            isLarge,
            density,
            dynamicScaleX = dynamicScaleX,
            dynamicScaleY = dynamicScaleY,
            dynamicReflow = dynamicReflow,
            clockEffect = clockEffect,
            awakeColors = baseColors,
            aodAccentColor = customAodColor,
        )
    }

    private fun effectiveAspect(): Float {
        if (!dynamicReflow) return design.aspect
        val ratio = dynamicScaleY / dynamicScaleX.coerceAtLeast(0.35f)
        return (design.aspect * ratio).coerceIn(0.20f, 5.0f)
    }

    /**
     * Exact tight local visual rectangle where [drawDesignInBounds] renders the clock numerals
     * inside this view, so Laras's Studio selection box hugs the clock 1:1 at every alignment
     * (`START`/`CENTER`/`END`) and every ultra-tall stretch ratio.
     */
    fun visualBoundsLocal(out: android.graphics.RectF): Boolean {
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return false
        val activeDesign = if (doze >= 0.5f) resolveEffectiveAodDesign() ?: design else design
        if (!isLarge) {
            val frame = frame()
            val drawW: Float
            val drawH: Float
            if (activeDesign.usesTextLineSmall) {
                drawH = viewH
                drawW = (frame?.let { activeDesign.smallWidth(it, viewH) } ?: viewW).coerceIn(1f, viewW)
            } else {
                drawH = min(viewH, viewW * activeDesign.aspect).coerceAtLeast(1f)
                drawW = (drawH / activeDesign.aspect.coerceAtLeast(0.1f)).coerceIn(1f, viewW)
            }
            val left = (viewW - drawW) * 0.5f
            val top = (viewH - drawH) * 0.5f
            out.set(left, top, left + drawW, top + drawH)
            if (activeDesign.preserveCircleAspect) {
                val (compX, compY) = circleAspectCompensation()
                if (compX != 1f || compY != 1f) {
                    val cx = viewW * 0.5f
                    val cy = viewH * 0.5f
                    out.set(
                        cx + (out.left - cx) * compX,
                        cy + (out.top - cy) * compY,
                        cx + (out.right - cx) * compX,
                        cy + (out.bottom - cy) * compY,
                    )
                }
            }
            return true
        }
        val aspect =
            if (dynamicReflow && activeDesign === design) effectiveAspect() else activeDesign.aspect
        val boxW = min(viewW, viewH / aspect.coerceAtLeast(0.1f))
        val boxH = boxW * aspect
        val left = when (style.align) {
            Align.START -> 0f
            Align.CENTER -> (viewW - boxW) * 0.5f
            Align.END -> viewW - boxW
        }
        val top = (viewH - boxH) * 0.5f
        out.set(left, top, left + boxW, top + boxH)
        if (activeDesign.preserveCircleAspect) {
            val (compX, compY) = circleAspectCompensation()
            if (compX != 1f || compY != 1f) {
                val cx = viewW * 0.5f
                val cy = viewH * 0.5f
                out.set(
                    cx + (out.left - cx) * compX,
                    cy + (out.top - cy) * compY,
                    cx + (out.right - cx) * compX,
                    cy + (out.bottom - cy) * compY,
                )
            }
        }
        return true
    }

    private fun naturalLargeBaseWidth(maxWidth: Int): Float {
        val screenW = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(1f)
        val fontBase = if (fontSizePx > 0f) fontSizePx * 1.9f else 280f * density
        // Leave headroom below maxWidth at scaleX = 1.0f so corner/edge scaling visibly grows!
        return min(fontBase, min(maxWidth.toFloat(), screenW) * 0.72f).coerceAtLeast(48f * density)
    }

    private fun recomputeOverflowScale(maxWidth: Int, maxHeight: Int) {
        if (!dynamicReflow) {
            dynamicOverflowScaleX = 1f
            dynamicOverflowScaleY = 1f
            return
        }
        val capW = maxWidth.coerceAtLeast(1).toFloat()
        val capH =
            (if (maxHeight == Int.MAX_VALUE) resources.displayMetrics.heightPixels else maxHeight)
                .coerceAtLeast(1)
                .toFloat()
        if (!isLarge) {
            val sY = dynamicScaleY.coerceIn(0.35f, 4.6f)
            val desiredH = (smallHeight().toFloat() * sY).coerceAtLeast(28f * density)
            val measH = desiredH.coerceAtMost(capH)
            val overflow = (desiredH / measH).coerceIn(1f, 4.6f)
            dynamicOverflowScaleX = overflow
            dynamicOverflowScaleY = overflow
            return
        }
        val base = naturalLargeBaseWidth(maxWidth)
        val sx = dynamicScaleX.coerceIn(0.35f, 3.0f)
        val sy = dynamicScaleY.coerceIn(0.35f, 4.6f)
        val desiredW = (base * style.scale * sx).coerceAtLeast(32f * density)
        val desiredH = (base * style.scale * design.aspect * sy).coerceAtLeast(32f * density)
        val fit = min(1f, min(capW / desiredW, capH / desiredH)).coerceAtLeast(0.1f)
        val overflow = (1f / fit).coerceIn(1f, 4.6f)
        dynamicOverflowScaleX = overflow
        dynamicOverflowScaleY = overflow
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val frame = frame()
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val maxWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            resources.displayMetrics.widthPixels
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val maxHeight = if (heightMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            MeasureSpec.getSize(heightMeasureSpec)
        }
        lastMaxWidth = maxWidth
        lastMaxHeight = maxHeight

        if (!isLarge) {
            val baseH = smallHeight().toFloat()
            val sY = if (dynamicReflow) dynamicScaleY.coerceIn(0.35f, 4.6f) else 1f
            val sX = if (dynamicReflow) dynamicScaleX.coerceIn(0.35f, 3.0f) else 1f
            val desiredH = (baseH * sY).coerceAtLeast(28f * density)
            val capH =
                (if (maxHeight == Int.MAX_VALUE) resources.displayMetrics.heightPixels else maxHeight)
                    .toFloat()
            val measuredH =
                if (heightMode == MeasureSpec.EXACTLY) {
                    maxHeight.coerceAtLeast(1)
                } else {
                    desiredH.coerceAtMost(capH).toInt().coerceAtLeast(1)
                }
            val altAod = resolveEffectiveAodDesign()
            val primaryW = frame?.let { design.smallWidth(it, measuredH.toFloat()) } ?: 0f
            val altW =
                if (altAod != null && frame != null) altAod.smallWidth(frame, measuredH.toFloat())
                else 0f
            val naturalW = max(primaryW, altW)
            val measuredW = min(naturalW.toInt().coerceAtLeast(1), maxWidth.coerceAtLeast(1))
            if (dynamicReflow) {
                val hRatio = (desiredH / measuredH.toFloat()).coerceIn(0.35f, 4.6f)
                val wRatio =
                    if (measuredW > 0 && naturalW > measuredW) (naturalW / measuredW).coerceIn(1f, 3.0f)
                    else 1f
                if (heightMode == MeasureSpec.EXACTLY) {
                    dynamicOverflowScaleY = hRatio
                    dynamicOverflowScaleX = (hRatio * (sX / sY)).coerceIn(0.35f, 3.0f)
                } else {
                    val over = max(hRatio, wRatio).coerceIn(1f, 4.6f)
                    dynamicOverflowScaleX = over
                    dynamicOverflowScaleY = over
                }
            } else {
                dynamicOverflowScaleX = 1f
                dynamicOverflowScaleY = 1f
            }
            setMeasuredDimension(measuredW, measuredH)
            return
        }

        val capH =
            (if (maxHeight == Int.MAX_VALUE) resources.displayMetrics.heightPixels else maxHeight)
                .coerceAtLeast(1)
                .toFloat()
        val base = naturalLargeBaseWidth(maxWidth)
        val sx = if (dynamicReflow) dynamicScaleX.coerceIn(0.35f, 3.0f) else 1f
        val sy = if (dynamicReflow) dynamicScaleY.coerceIn(0.35f, 4.6f) else 1f
        val desiredW = (base * style.scale * sx).coerceAtLeast(32f * density)
        val desiredH = (base * style.scale * design.aspect * sy).coerceAtLeast(32f * density)
        val fit = min(1f, min(maxWidth.coerceAtLeast(1).toFloat() / desiredW, capH / desiredH))
            .coerceAtLeast(0.1f)
        val boxW = (desiredW * fit).toInt().coerceAtLeast(1)
        val boxH = (desiredH * fit).toInt().coerceAtLeast(1)
        if (dynamicReflow) {
            val over = (1f / fit).coerceIn(1f, 4.6f)
            dynamicOverflowScaleX = over
            dynamicOverflowScaleY = over
        } else {
            dynamicOverflowScaleX = 1f
            dynamicOverflowScaleY = 1f
        }
        val measuredW =
            if (
                widthMode == MeasureSpec.EXACTLY ||
                    style.align != Align.CENTER ||
                    resolveEffectiveAodDesign() != null
            ) {
                maxWidth
            } else {
                boxW
            }
        setMeasuredDimension(measuredW, boxH)
    }

    private fun smallHeight(): Int {
        val base = if (fontSizePx > 0f) fontSizePx * 1.3f else 114f * density
        val smallScale = style.smallScale ?: design.smallScale
        return (base * smallScale).toInt().coerceAtLeast(1)
    }

    private fun resolveEffectiveAodDesign(): ClockDesign? {
        aodDesign?.let { if (it.id != design.id) return it }
        val overrideId = aodClockFaceOverride
        val targetId = if (overrideId != null) overrideId else globalAodClockFace
        return resolveDesignByName(targetId)?.takeIf { it.id != design.id }
    }

    private fun resolveDesignByName(raw: String?): ClockDesign? {
        if (raw.isNullOrBlank() || raw == "same") return null
        val id =
            if (raw.trimStart().startsWith("{")) {
                runCatching { JSONObject(raw).optString("clockId", "") }.getOrDefault("")
            } else {
                raw.trim()
            }
        if (id.isBlank() || id.equals("same", ignoreCase = true)) return null
        return YasvaraClockProvider.DESIGNS.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }

    private fun drawDesignInBounds(
        canvas: Canvas,
        targetDesign: ClockDesign,
        frame: ClockFrame,
        viewW: Float,
        viewH: Float,
    ) {
        val dispW = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(1f)
        val dispH = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(1f)
        if (targetDesign === Ios27GlassClockDesign) {
            getLocationOnScreen(scratchScreenLoc)
        }
        if (!isLarge) {
            val drawFrame =
                if (targetDesign === Ios27GlassClockDesign) {
                    frame.withScreenOrigin(
                        scratchScreenLoc[0].toFloat(),
                        scratchScreenLoc[1].toFloat(),
                        dispW,
                        dispH,
                    )
                } else {
                    frame
                }
            if (targetDesign.preserveCircleAspect) {
                val (compX, compY) = circleAspectCompensation()
                if (compX != 1f || compY != 1f) {
                    canvas.save()
                    canvas.scale(compX, compY, viewW * 0.5f, viewH * 0.5f)
                    targetDesign.drawSmall(canvas, drawFrame, viewW, viewH)
                    canvas.restore()
                    return
                }
            }
            targetDesign.drawSmall(canvas, drawFrame, viewW, viewH)
            return
        }
        val aspect =
            if (dynamicReflow && targetDesign === design) effectiveAspect() else targetDesign.aspect
        val boxW = min(viewW, viewH / aspect.coerceAtLeast(0.1f))
        val boxH = boxW * aspect
        val left = when (style.align) {
            Align.START -> 0f
            Align.CENTER -> (viewW - boxW) * 0.5f
            Align.END -> viewW - boxW
        }
        val top = (viewH - boxH) * 0.5f
        val drawFrame =
            if (targetDesign === Ios27GlassClockDesign) {
                frame.withScreenOrigin(
                    scratchScreenLoc[0] + left,
                    scratchScreenLoc[1] + top,
                    dispW,
                    dispH,
                )
            } else {
                frame
            }
        canvas.save()
        if (targetDesign.preserveCircleAspect) {
            val (compX, compY) = circleAspectCompensation()
            if (compX != 1f || compY != 1f) {
                canvas.scale(compX, compY, viewW * 0.5f, viewH * 0.5f)
            }
        }
        canvas.translate(left, top)
        targetDesign.drawLarge(canvas, drawFrame, boxW, boxH)
        canvas.restore()
    }

    override fun onDraw(canvas: Canvas) {
        val frame = frame() ?: return
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        val smooth = frame.dozeSmooth
        val morph = aodMorphOverride ?: globalAodMorph
        val altAod = resolveEffectiveAodDesign()

        canvas.save()
        if (smooth > 0.005f && morph == "scale_glide") {
            val glide = 1f - 0.08f * smooth
            canvas.scale(glide, glide, viewW * 0.5f, viewH * 0.5f)
        }

        if (altAod != null && smooth > 0.005f) {
            if (smooth >= 0.995f) {
                drawDesignInBounds(canvas, altAod, frame, viewW, viewH)
            } else {
                // Liquid Optical Morph: matched-scale convergence paired with RenderEffect Gaussian bridge
                val primaryAlpha = ((1f - smooth).pow(1.15f) * 255f).toInt().coerceIn(0, 255)
                val secondaryAlpha = (smooth.pow(1.15f) * 255f).toInt().coerceIn(0, 255)
                if (primaryAlpha > 0) {
                    val s1 = 1f - 0.10f * smooth
                    canvas.saveLayerAlpha(0f, 0f, viewW, viewH, primaryAlpha)
                    canvas.scale(s1, s1, viewW * 0.5f, viewH * 0.5f)
                    drawDesignInBounds(canvas, design, frame.withOutline(false), viewW, viewH)
                    canvas.restore()
                }
                if (secondaryAlpha > 0) {
                    val s2 = 0.90f + 0.10f * smooth
                    canvas.saveLayerAlpha(0f, 0f, viewW, viewH, secondaryAlpha)
                    canvas.scale(s2, s2, viewW * 0.5f, viewH * 0.5f)
                    val aodOutline = frame.style.aod == AodLook.OUTLINE
                    drawDesignInBounds(canvas, altAod, frame.withOutline(aodOutline), viewW, viewH)
                    canvas.restore()
                }
            }
        } else if (
            frame.style.aod == AodLook.OUTLINE &&
                design !== GlassStretchDesign &&
                design !== BubbleDesign &&
                design !== Ios27GlassClockDesign &&
                smooth > 0.01f &&
                smooth < 0.99f
        ) {
            // Smooth 120 Hz continuous fill -> OLED outline cross-morph (no 0.5f snap!)
            val fillA = ((1f - smooth) * 255f).toInt().coerceIn(0, 255)
            val strokeA = (smooth * 255f).toInt().coerceIn(0, 255)
            if (fillA > 0) {
                canvas.saveLayerAlpha(0f, 0f, viewW, viewH, fillA)
                drawDesignInBounds(canvas, design, frame.withOutline(false), viewW, viewH)
                canvas.restore()
            }
            if (strokeA > 0) {
                canvas.saveLayerAlpha(0f, 0f, viewW, viewH, strokeA)
                drawDesignInBounds(canvas, design, frame.withOutline(true), viewW, viewH)
                canvas.restore()
            }
        } else if (morph == "fade" && smooth > 0.005f) {
            val fadeA = ((1f - 0.18f * smooth) * 255f).toInt().coerceIn(0, 255)
            canvas.saveLayerAlpha(0f, 0f, viewW, viewH, fadeA)
            drawDesignInBounds(canvas, design, frame, viewW, viewH)
            canvas.restore()
        } else {
            drawDesignInBounds(canvas, design, frame, viewW, viewH)
        }

        canvas.restore()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (design === Ios27GlassClockDesign) {
            Ios27ClockBackdrop.addListener(backdropListener)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        Ios27ClockBackdrop.removeListener(backdropListener)
        changeAnimator.cancel()
        dozeAnimator?.cancel()
        dozeAnimator = null
        visualDoze = doze
        lastAppliedBlurSteps = -1
        isApplyingMorphBlur = true
        try {
            super.setRenderEffect(baseRenderEffect)
        } finally {
            isApplyingMorphBlur = false
        }
        change = 1f
    }

    companion object {
        @Volatile var globalAodMorph: String = "outline"
        @Volatile var globalAodAccentColor: Int = 0
        @Volatile var globalAodClockFace: String = ""
        private const val CHANGE_MS = 650L
        private const val DOZE_MORPH_MS = 420L
        private const val PULSE_MS = 180L
        private val EMPHASIZED = PathInterpolator(0.2f, 0f, 0f, 1f)
    }
}
