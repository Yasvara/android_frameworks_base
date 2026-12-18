/*
 * Copyright (C) 2014 The Android Open Source Project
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
 * limitations under the License
 */

package com.android.systemui.statusbar.notification.row;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewRootImpl;
import android.view.ViewTreeObserver;

import androidx.annotation.NonNull;

import com.android.internal.graphics.drawable.BackgroundBlurDrawable;
import com.android.systemui.res.R;
import com.android.systemui.statusbar.AlphaOptimizedButton;
import com.android.systemui.yasvara.theme.YasKacaState;
import com.android.systemui.yasvara.ui.ColorOsAgslViewRenderer;

public class FooterViewButton extends AlphaOptimizedButton {

    private BackgroundBlurDrawable mBlurDrawable;
    private ColorOsAgslViewRenderer mColorOsAgslRenderer;
    private final Rect mVisibleRect = new Rect();
    private final int mDefaultBlurRadius;
    private final int mVerticalInsetPx;
    private int mAppliedBlurRadius = -1;
    private int mAppliedBlurAlpha = -1;
    private boolean mAppliedBlurVisible = false;
    private boolean mPreDrawAttached = false;

    private final ViewTreeObserver.OnPreDrawListener mPreDrawListener = () -> {
        syncBlurState();
        return true;
    };
    private final Runnable mSuppressGlassListener = () -> {
        if (mBlurDrawable != null && YasKacaState.suppressShadeGlass) {
            applyBlurState(false, 0, 0);
        }
    };
    private final Runnable mKacaStateListener = () -> {
        if (!"coloros".equals(YasKacaState.qsConfig.getStyle())) {
            mColorOsAgslRenderer = null;
        }
        syncBlurState();
        invalidate();
    };

    public FooterViewButton(Context context) {
        this(context, null);
    }

    public FooterViewButton(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public FooterViewButton(Context context, AttributeSet attrs, int defStyleAttr) {
        this(context, attrs, defStyleAttr, 0);
    }

    public FooterViewButton(Context context, AttributeSet attrs, int defStyleAttr,
            int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        mDefaultBlurRadius = getResources().getDimensionPixelSize(
                R.dimen.notification_background_blur_radius);
        // Matches notif_footer_btn_background.xml 4dp vertical inset.
        mVerticalInsetPx = Math.round(4f * getResources().getDisplayMetrics().density);
    }

    private float computeEffectiveAlpha() {
        float alpha = getAlpha();
        if (alpha <= 0.01f) return 0f;
        ViewParent p = getParent();
        for (int depth = 0; depth < 5 && p instanceof View; depth++) {
            final View pv = (View) p;
            alpha *= pv.getAlpha();
            if (alpha <= 0.01f) return 0f;
            p = pv.getParent();
        }
        return Math.min(1f, alpha);
    }

    private void ensureBlurDrawable() {
        if (mBlurDrawable != null || !isAttachedToWindow()) return;
        final ViewRootImpl viewRoot = getViewRootImpl();
        if (viewRoot == null) return;
        attachPreDraw();
        mBlurDrawable = viewRoot.createBackgroundBlurDrawable();
        YasKacaState.INSTANCE.addSuppressShadeGlassListener(mSuppressGlassListener);
        mBlurDrawable.setXfermode(null);
        mBlurDrawable.setColor(Color.TRANSPARENT);
        mBlurDrawable.setBlurRadius(0);
        mBlurDrawable.setVisible(false, false);
        mAppliedBlurRadius = 0;
        mAppliedBlurAlpha = 255;
        mAppliedBlurVisible = false;
    }

    private void teardownBlurDrawable() {
        detachPreDraw();
        YasKacaState.INSTANCE.removeSuppressShadeGlassListener(mSuppressGlassListener);
        if (mBlurDrawable != null) {
            applyBlurState(false, 0, 0);
            mBlurDrawable = null;
        }
        mAppliedBlurRadius = -1;
        mAppliedBlurAlpha = -1;
        mAppliedBlurVisible = false;
    }

    private void syncBlurState() {
        final boolean wantGlass = YasKacaState.isGlassSurface && !YasKacaState.blurDisabled;
        if (!wantGlass) {
            if (mBlurDrawable != null) {
                teardownBlurDrawable();
            }
            return;
        }
        if (mBlurDrawable == null) {
            ensureBlurDrawable();
            if (mBlurDrawable == null) return;
        }
        if (!isAttachedToWindow() || !isShown() || YasKacaState.suppressShadeGlass) {
            applyBlurState(false, 0, 0);
            return;
        }
        final int w = getWidth();
        final boolean isCustomSkin = YasKacaState.qsConfig.isCustomSkinActive();
        final int h = isCustomSkin ? getHeight() : (getHeight() - 2 * mVerticalInsetPx);
        final float effAlpha = (w > 4 && h > 4) ? computeEffectiveAlpha() : 0f;
        final int alphaInt = Math.round(effAlpha * 255f);
        final boolean onScreen = alphaInt > 2 && getGlobalVisibleRect(mVisibleRect)
                && mVisibleRect.width() >= 8 && mVisibleRect.height() >= 8;
        final int targetRadius;
        if (!onScreen) {
            targetRadius = 0;
        } else if (YasKacaState.shadeBlurRadius > 0) {
            targetRadius = YasKacaState.shadeBlurRadius;
        } else if (YasKacaState.isBackdropActive && YasKacaState.isShadeExpanding) {
            targetRadius = 0;
        } else {
            targetRadius = mDefaultBlurRadius;
        }
        applyBlurState(targetRadius > 0 && alphaInt > 2, targetRadius, alphaInt);
    }

    private void applyBlurState(boolean visible, int radius, int alphaInt) {
        if (mBlurDrawable == null) return;
        if (visible) {
            if (mAppliedBlurRadius != radius) {
                mBlurDrawable.setBlurRadius(radius);
                mAppliedBlurRadius = radius;
            }
            if (mAppliedBlurAlpha != alphaInt) {
                mBlurDrawable.setAlpha(alphaInt);
                mAppliedBlurAlpha = alphaInt;
            }
            if (!mAppliedBlurVisible) {
                mBlurDrawable.setVisible(true, false);
                mAppliedBlurVisible = true;
                invalidate();
            }
        } else {
            if (mAppliedBlurVisible) {
                mBlurDrawable.setVisible(false, false);
                mAppliedBlurVisible = false;
                invalidate();
            }
            if (mAppliedBlurRadius != 0) {
                mBlurDrawable.setBlurRadius(0);
                mAppliedBlurRadius = 0;
            }
        }
    }

    private void attachPreDraw() {
        if (mPreDrawAttached) return;
        final ViewTreeObserver vto = getViewTreeObserver();
        if (vto.isAlive()) {
            vto.addOnPreDrawListener(mPreDrawListener);
            mPreDrawAttached = true;
        }
    }

    private void detachPreDraw() {
        if (!mPreDrawAttached) return;
        final ViewTreeObserver vto = getViewTreeObserver();
        if (vto.isAlive()) {
            vto.removeOnPreDrawListener(mPreDrawListener);
        }
        mPreDrawAttached = false;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        YasKacaState.addStateChangeListener(mKacaStateListener);
        if (YasKacaState.isGlassSurface && !YasKacaState.blurDisabled) {
            ensureBlurDrawable();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        YasKacaState.removeStateChangeListener(mKacaStateListener);
        teardownBlurDrawable();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (mBlurDrawable != null && visibility != VISIBLE) {
            applyBlurState(false, 0, 0);
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (mBlurDrawable != null && visibility != VISIBLE) {
            applyBlurState(false, 0, 0);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        syncBlurState();
        final boolean isCustomSkin = YasKacaState.qsConfig.isCustomSkinActive();
        final boolean isColorOs = "coloros".equals(YasKacaState.qsConfig.getStyle());
        final int w = getWidth();
        final int top = isCustomSkin ? 0 : mVerticalInsetPx;
        final int bottom = isCustomSkin ? getHeight() : (getHeight() - mVerticalInsetPx);
        final int h = bottom - top;
        if (canvas.isHardwareAccelerated() && w > 4 && h > 4) {
            final float pillR = h * 0.5f;
            final boolean hasBlur = mBlurDrawable != null && mAppliedBlurVisible;
            if (hasBlur) {
                mBlurDrawable.setBounds(0, top, w, bottom);
                mBlurDrawable.setCornerRadius(pillR);
                mBlurDrawable.draw(canvas);
            }
            if (isColorOs) {
                if (mColorOsAgslRenderer == null) {
                    mColorOsAgslRenderer = new ColorOsAgslViewRenderer();
                }
                final boolean isDark =
                        (getResources().getConfiguration().uiMode
                                & Configuration.UI_MODE_NIGHT_MASK)
                                == Configuration.UI_MODE_NIGHT_YES;
                final float density = getResources().getDisplayMetrics().density;
                mColorOsAgslRenderer.draw(
                        canvas,
                        0f,
                        top,
                        w,
                        bottom,
                        pillR,
                        pillR,
                        1f,
                        isDark,
                        hasBlur,
                        Float.isFinite(density) ? density : 1f);
            }
        }
        super.onDraw(canvas);
    }

    /**
     * This method returns the drawing rect for the view which is different from the regular
     * drawing rect, since we layout all children in the {@link NotificationStackScrollLayout} at
     * position 0 and usually the translation is neglected. The standard implementation doesn't
     * account for translation.
     *
     * @param outRect The (scrolled) drawing bounds of the view.
     */
    @Override
    public void getDrawingRect(Rect outRect) {
        super.getDrawingRect(outRect);
        float translationX = ((ViewGroup) mParent).getTranslationX();
        float translationY = ((ViewGroup) mParent).getTranslationY();
        outRect.left += translationX;
        outRect.right += translationX;
        outRect.top += translationY;
        outRect.bottom += translationY;
    }
}
