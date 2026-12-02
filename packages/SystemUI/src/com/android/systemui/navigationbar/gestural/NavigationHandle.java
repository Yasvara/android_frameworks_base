/*
 * Copyright (C) 2020 The Android Open Source Project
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

package com.android.systemui.navigationbar.gestural;

import android.animation.ArgbEvaluator;
import android.animation.ObjectAnimator;
import android.annotation.ColorInt;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.util.FloatProperty;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.animation.Interpolator;

import com.android.app.animation.Interpolators;
import com.android.settingslib.Utils;
import com.android.systemui.navigationbar.views.buttons.ButtonInterface;
import com.android.systemui.res.R;
import com.android.systemui.yasvara.effects.YasNavbarConfig;
import com.android.systemui.yasvara.effects.YasSystemEffectsPolicy;

public class NavigationHandle extends View implements ButtonInterface {

    private static final float[] GLOW_PAD_X_DP = { 6.0f, 3.6f, 1.6f };
    private static final float[] GLOW_PAD_Y_DP = { 4.2f, 2.4f, 1.1f };
    private static final float[] GLOW_ALPHA_MUL = { 0.12f, 0.24f, 0.42f };

    protected final Paint mPaint = new Paint();
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRectF = new RectF();
    private LinearGradient mHairlineShader;
    private float mLastHairlineLeft = Float.NaN;
    private float mLastHairlineRight = Float.NaN;
    private int mLastHairlineRgb = 0;
    private int mLastHairlineAlpha = -1;
    private @ColorInt final int mLightColor;
    private @ColorInt final int mDarkColor;
    protected final float mRadius;
    protected final float mBottom;
    private final float mAdditionalWidthForAnimation;
    private final float mAdditionalHeightForAnimation;
    private final float mShrinkWidthForAnimation;
    private boolean mRequiresInvalidate;
    private boolean mShrink;

    private ObjectAnimator mPulseAnimator = null;
    private float mPulseAnimationProgress;

    private static final FloatProperty<NavigationHandle> PULSE_ANIMATION_PROGRESS =
            new FloatProperty<>("pulseAnimationProgress") {
                @Override
                public Float get(NavigationHandle controller) {
                    return controller.getPulseAnimationProgress();
                }

                @Override
                public void setValue(NavigationHandle controller, float progress) {
                    controller.setPulseAnimationProgress(progress);
                }
            };

    public NavigationHandle(Context context) {
        this(context, null);
    }

    public NavigationHandle(Context context, AttributeSet attr) {
        super(context, attr);
        final Resources res = context.getResources();
        mRadius = res.getDimension(R.dimen.navigation_handle_radius);
        mBottom = res.getDimension(R.dimen.navigation_handle_bottom);
        mAdditionalWidthForAnimation =
                res.getDimension(R.dimen.navigation_home_handle_additional_width_for_animation);
        mAdditionalHeightForAnimation =
                res.getDimension(R.dimen.navigation_home_handle_additional_height_for_animation);
        mShrinkWidthForAnimation =
                res.getDimension(R.dimen.navigation_home_handle_shrink_width_for_animation);

        final int dualToneDarkTheme = Utils.getThemeAttr(context, R.attr.darkIconTheme);
        final int dualToneLightTheme = Utils.getThemeAttr(context, R.attr.lightIconTheme);
        Context lightContext = new ContextThemeWrapper(context, dualToneLightTheme);
        Context darkContext = new ContextThemeWrapper(context, dualToneDarkTheme);
        mLightColor = Utils.getColorAttrDefaultColor(lightContext, R.attr.homeHandleColor);
        mDarkColor = Utils.getColorAttrDefaultColor(darkContext, R.attr.homeHandleColor);
        mPaint.setAntiAlias(true);
        mStrokePaint.setStyle(Paint.Style.STROKE);
        setFocusable(false);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        if (getClass() != NavigationHandle.class) {
            return;
        }
        final YasNavbarConfig navCfg = YasSystemEffectsPolicy.getCurrentNavbar();
        if (navCfg.isCustomized()) {
            final float density = getResources().getDisplayMetrics().density;
            final float extraPad = ("glow".equals(navCfg.getStyle()) ? 24f : 12f) * density;
            final int desiredW = Math.round(navCfg.getPillLengthDp() * density
                    + mAdditionalWidthForAnimation + extraPad);
            if (desiredW > getMeasuredWidth()) {
                setMeasuredDimension(desiredW, getMeasuredHeight());
            }
        }
    }

    @Override
    public void setAlpha(float alpha) {
        super.setAlpha(alpha);
        if (alpha > 0f && mRequiresInvalidate) {
            mRequiresInvalidate = false;
            invalidate();
        }
    }

    private static int clampAlpha(int alpha) {
        return Math.max(0, Math.min(255, alpha));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        // Draw that bar
        int navHeight = getHeight();
        float additionalHeight;
        float additionalWidth;
        if (mShrink) {
            additionalHeight = 0;
            additionalWidth = -mShrinkWidthForAnimation * mPulseAnimationProgress;
        } else {
            additionalHeight = mAdditionalHeightForAnimation * mPulseAnimationProgress;
            additionalWidth = mAdditionalWidthForAnimation * mPulseAnimationProgress;
        }

        // Yasvara live hot-reload navbar pill styles & continuous geometry (zero overhead on stock)
        final YasNavbarConfig navCfg = YasSystemEffectsPolicy.getCurrentNavbar();
        if (!navCfg.isCustomized()) {
            float height = mRadius * 2 + additionalHeight;
            float width = getWidth() + additionalWidth;
            float x = -additionalWidth;
            float y = navHeight - mBottom - height + (additionalHeight / 2);
            float adjustedRadius = height / 2;
            canvas.drawRoundRect(x, y, width, y + height, adjustedRadius, adjustedRadius, mPaint);
            return;
        }

        final float density = getResources().getDisplayMetrics().density;
        final float h = navCfg.getPillThicknessDp() * density + additionalHeight;
        final float w = Math.max(1f, navCfg.getPillLengthDp() * density + additionalWidth);
        final float cx = getWidth() * 0.5f;
        final float left = cx - w * 0.5f;
        final float right = cx + w * 0.5f;
        final float bottomOffsetPx = navCfg.getBottomOffsetDp() * density;
        final float top = navHeight - bottomOffsetPx - h + (additionalHeight * 0.5f);
        final float bottom = top + h;
        final float cy = (top + bottom) * 0.5f;
        final float r = navCfg.getCornerRadiusDp() >= 0f
                ? Math.min(navCfg.getCornerRadiusDp() * density, h * 0.5f)
                : (h * 0.5f);

        final int savedColor = mPaint.getColor();
        final int savedAlpha = mPaint.getAlpha();
        final int rgb = savedColor & 0x00FFFFFF;
        final int baseAlpha = clampAlpha(Math.round(savedAlpha * (navCfg.getPillOpacity() / 100f)));
        if (baseAlpha <= 0) {
            return;
        }

        final String style = navCfg.getStyle();
        switch (style) {
            case "capsule": {
                mPaint.setShader(null);
                mPaint.setColor((clampAlpha(Math.round(baseAlpha * 0.28f)) << 24) | rgb);
                mRectF.set(left, top, right, bottom);
                canvas.drawRoundRect(mRectF, r, r, mPaint);

                final float strokeW = 1.1f * density;
                final float halfStroke = strokeW * 0.5f;
                mStrokePaint.setStrokeWidth(strokeW);
                mStrokePaint.setStrokeCap(Paint.Cap.BUTT);
                mStrokePaint.setColor((clampAlpha(Math.round(baseAlpha * 0.92f)) << 24) | rgb);
                mRectF.set(
                        left + halfStroke, top + halfStroke,
                        right - halfStroke, bottom - halfStroke);
                final float innerR = Math.max(0f, r - halfStroke);
                canvas.drawRoundRect(mRectF, innerR, innerR, mStrokePaint);

                final float hlInset = Math.max(r, strokeW * 1.5f);
                final float hlLeft = left + hlInset;
                final float hlRight = right - hlInset;
                if (hlRight > hlLeft) {
                    final float hlY = top + strokeW + 0.35f * density;
                    mStrokePaint.setStrokeWidth(0.75f * density);
                    mStrokePaint.setStrokeCap(Paint.Cap.ROUND);
                    mStrokePaint.setColor(
                            (clampAlpha(Math.round(baseAlpha * 0.45f)) << 24) | 0x00FFFFFF);
                    canvas.drawLine(hlLeft, hlY, hlRight, hlY, mStrokePaint);
                }
                break;
            }
            case "split": {
                mPaint.setShader(null);
                mPaint.setColor((baseAlpha << 24) | rgb);
                final float gap = Math.max(8f * density, w * 0.14f);
                final float segW = (w - gap) * 0.5f;
                if (segW > 1f) {
                    final float segR = Math.min(r, segW * 0.5f);
                    mRectF.set(left, top, left + segW, bottom);
                    canvas.drawRoundRect(mRectF, segR, segR, mPaint);
                    mRectF.set(right - segW, top, right, bottom);
                    canvas.drawRoundRect(mRectF, segR, segR, mPaint);
                } else {
                    mRectF.set(left, top, right, bottom);
                    canvas.drawRoundRect(mRectF, r, r, mPaint);
                }
                break;
            }
            case "dot": {
                mPaint.setShader(null);
                mPaint.setColor((baseAlpha << 24) | rgb);
                final float clampedDotW = Math.max(h * 1.6f, Math.min(h * 4.5f, w * 0.22f));
                final float dotW = Math.min(w, clampedDotW);
                final float dotR = Math.min(r, dotW * 0.5f);
                mRectF.set(cx - dotW * 0.5f, top, cx + dotW * 0.5f, bottom);
                canvas.drawRoundRect(mRectF, dotR, dotR, mPaint);

                final float microR = Math.max(1.25f * density, h * 0.34f);
                final float flankGap = Math.max(5f * density, h * 1.25f);
                final float flankOffset = dotW * 0.5f + flankGap + microR;
                mPaint.setColor((clampAlpha(Math.round(baseAlpha * 0.45f)) << 24) | rgb);
                canvas.drawCircle(cx - flankOffset, cy, microR, mPaint);
                canvas.drawCircle(cx + flankOffset, cy, microR, mPaint);
                break;
            }
            case "glow": {
                mPaint.setShader(null);
                for (int i = 0; i < GLOW_ALPHA_MUL.length; i++) {
                    final float gx = GLOW_PAD_X_DP[i] * density;
                    final float gy = GLOW_PAD_Y_DP[i] * density;
                    final float gr = r + gy;
                    mPaint.setColor(
                            (clampAlpha(Math.round(baseAlpha * GLOW_ALPHA_MUL[i])) << 24) | rgb);
                    mRectF.set(left - gx, top - gy, right + gx, bottom + gy);
                    canvas.drawRoundRect(mRectF, gr, gr, mPaint);
                }
                mPaint.setColor((baseAlpha << 24) | rgb);
                mRectF.set(left, top, right, bottom);
                canvas.drawRoundRect(mRectF, r, r, mPaint);
                break;
            }
            case "hairline": {
                final float lineH = Math.min(h, 2.2f * density);
                final float lineTop = cy - lineH * 0.5f;
                final float lineBottom = cy + lineH * 0.5f;
                final float lineR = Math.min(r, lineH * 0.5f);
                if (mHairlineShader == null
                        || mLastHairlineLeft != left
                        || mLastHairlineRight != right
                        || mLastHairlineRgb != rgb
                        || mLastHairlineAlpha != baseAlpha) {
                    final int fullColor = (baseAlpha << 24) | rgb;
                    mHairlineShader = new LinearGradient(
                            left, cy, right, cy,
                            new int[] { rgb, fullColor, fullColor, rgb },
                            new float[] { 0f, 0.12f, 0.88f, 1f },
                            Shader.TileMode.CLAMP);
                    mLastHairlineLeft = left;
                    mLastHairlineRight = right;
                    mLastHairlineRgb = rgb;
                    mLastHairlineAlpha = baseAlpha;
                }
                mPaint.setColor(Color.WHITE);
                mPaint.setShader(mHairlineShader);
                mRectF.set(left, lineTop, right, lineBottom);
                canvas.drawRoundRect(mRectF, lineR, lineR, mPaint);
                mPaint.setShader(null);
                break;
            }
            case "stock":
            default: {
                mPaint.setShader(null);
                mPaint.setColor((baseAlpha << 24) | rgb);
                mRectF.set(left, top, right, bottom);
                canvas.drawRoundRect(mRectF, r, r, mPaint);
                break;
            }
        }

        mPaint.setShader(null);
        mPaint.setColor(savedColor);
        mPaint.setAlpha(savedAlpha);
    }

    @Override
    public void setImageDrawable(Drawable drawable) {}

    @Override
    public void abortCurrentGesture() {}

    @Override
    public void setVertical(boolean vertical) {}

    @Override
    public void setDarkIntensity(float intensity) {
        int color = (int) ArgbEvaluator.getInstance().evaluate(intensity, mLightColor, mDarkColor);
        if (mPaint.getColor() != color) {
            mPaint.setColor(color);
            if (getVisibility() == VISIBLE && getAlpha() > 0) {
                invalidate();
            } else {
                // If we are currently invisible, then invalidate when we are next made visible
                mRequiresInvalidate = true;
            }
        }
    }

    @Override
    public void setDelayTouchFeedback(boolean shouldDelay) {}

    @Override
    public void animateLongPress(boolean isTouchDown, boolean shrink, long durationMs) {
        if (mPulseAnimator != null) {
            mPulseAnimator.cancel();
        }

        mShrink = shrink;
        Interpolator interpolator;
        if (shrink) {
            interpolator = Interpolators.LEGACY_DECELERATE;
        } else {
            if (isTouchDown) {
                // For now we animate the navbar expanding and contracting so that the navbar is
                // the original size by the end of {@code duration}. This is because a screenshot
                // is taken at that point and we don't want to capture the larger navbar.
                // TODO(b/306400785): Determine a way to exclude navbar from the screenshot.

                // Fraction of the touch down animation to expand; remaining is used to contract
                // again.
                float expandFraction = 0.9f;
                interpolator = t -> t <= expandFraction
                        ? Interpolators.clampToProgress(Interpolators.LEGACY, t, 0, expandFraction)
                        : 1 - Interpolators.clampToProgress(
                                Interpolators.LINEAR, t, expandFraction, 1);
            } else {
                interpolator = Interpolators.LEGACY_DECELERATE;
            }
        }

        mPulseAnimator =
                ObjectAnimator.ofFloat(this, PULSE_ANIMATION_PROGRESS, isTouchDown ? 1 : 0);
        mPulseAnimator.setDuration(durationMs).setInterpolator(interpolator);
        mPulseAnimator.start();
    }

    private void setPulseAnimationProgress(float pulseAnimationProgress) {
        mPulseAnimationProgress = pulseAnimationProgress;
        invalidate();
    }

    private float getPulseAnimationProgress() {
        return mPulseAnimationProgress;
    }
}
