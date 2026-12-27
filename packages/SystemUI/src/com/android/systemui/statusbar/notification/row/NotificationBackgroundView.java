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

import static com.android.systemui.shared.system.BlurUtils.isLockscreenBlurForNotificationsEnabled;
import static com.android.systemui.util.ColorUtilKt.hexColorString;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewRootImpl;
import android.view.ViewTreeObserver;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

import com.android.internal.graphics.ColorUtils;
import com.android.internal.graphics.drawable.BackgroundBlurDrawable;
import com.android.internal.util.ContrastColorUtil;
import com.android.systemui.Dumpable;
import com.android.systemui.common.shared.colors.SurfaceEffectColors;
import com.android.systemui.res.R;
import com.android.systemui.statusbar.notification.shared.AlphaPropagationHelper;
import com.android.systemui.statusbar.notification.shared.ParentAlphaListener;
import com.android.systemui.statusbar.notification.shared.NotificationAddXOnHoverToDismiss;
import com.android.systemui.util.Assert;
import com.android.systemui.util.DrawableDumpKt;
import com.android.systemui.yasvara.theme.YasKacaState;
import com.android.systemui.yasvara.ui.ColorOsAgslViewRenderer;

import com.google.android.material.focus.FocusRingDrawable;

import java.io.PrintWriter;
import java.util.Arrays;
import java.util.Objects;

/**
 * A view that can be used for both the dimmed and normal background of an notification.
 */
public class NotificationBackgroundView extends View implements Dumpable,
        ExpandableNotificationRow.DismissButtonTargetVisibilityListener, ParentAlphaListener {

    private final boolean mDontModifyCorners;
    private Drawable mBackground;
    private int mClipTopAmount;
    private int mTopOverlap;
    private int mBottomOverlap;
    private int mClipBottomAmount;
    private int mTintColor;
    @Nullable private Integer mRippleColor;
    private final float[] mCornerRadii = new float[8];
    private final float[] mYasSkinCornerRadii = new float[8];
    @Nullable private ColorOsAgslViewRenderer mColorOsAgslRenderer;
    private final Paint mHyperOsRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mHyperOsRimPath = new Path();
    private final RectF mHyperOsRimRect = new RectF();
    @Nullable private String mLastAppliedStyle;
    private boolean mBottomIsRounded;
    private boolean mBottomAmountClips = true;
    private int mActualHeight = -1;
    private int mActualWidth = -1;
    private boolean mExpandAnimationRunning;
    private int mExpandAnimationWidth = -1;
    private int mExpandAnimationHeight = -1;
    private int mDrawableAlpha = 255;
    private final ColorStateList mLightColoredStatefulColors;
    private final ColorStateList mDarkColoredStatefulColors;
    private int mNormalColor;
    private final int convexR = 9;
    private final int concaveR = 22;
    private BackgroundBlurDrawable mBackgroundBlurDrawable;
    private final Rect mVisibleRect = new Rect();
    private final int mDefaultBlurRadius;
    private final float mDefaultCornerRadius;
    private final float mSmallCornerRadius;
    private int mAppliedBlurRadius = -1;
    private int mAppliedBlurAlpha = -1;
    private boolean mAppliedBlurVisible = false;
    private boolean mPreDrawAttached = false;
    private final ViewTreeObserver.OnPreDrawListener mBlurPreDrawListener = () -> {
        syncBlurState();
        return true;
    };
    private final Runnable mSuppressGlassListener = () -> {
        if (mBackgroundBlurDrawable != null && YasKacaState.suppressShadeGlass) {
            applyBlurDrawableState(false, 0, 0);
        }
    };
    private final Runnable mKacaStateListener = this::onYasKacaStateChanged;
    @VisibleForTesting
    protected View.OnAttachStateChangeListener mOnAttachStateChangeListener;

    // True only if the dismiss button is visible.
    private boolean mDrawDismissButtonCutout = false;

    // For rendering lockscreen notification blur
    private final int mBlurRadius;
    private BackgroundBlurDrawable mBlurDrawable;
    private boolean mShouldBlurBehind;
    private boolean mFocused;
    private int mBlurDrawableAlpha = 255;
    private final AlphaPropagationHelper mAlphaPropagationHelper = new AlphaPropagationHelper(
            combinedAlpha -> {
                mBlurDrawableAlpha = (int) (255 * combinedAlpha);

                if (mBlurDrawable != null) {
                    boolean needsToRefresh = mBlurDrawableAlpha > 0
                            && mBlurDrawable.getAlpha() == 0;

                    mBlurDrawable.setAlpha(mBlurDrawableAlpha);

                    // Force invalidate so that BackgroundBlurDrawable can get its dummy
                    // RenderNode to redraw and then trigger its internal position update
                    // listener to get the render node bounds to send to SF. Without this,
                    // the position update listener stops listening when alpha is set to 0.
                    // Without any redraw that involves a position update, the internal bounds
                    // don't get updated.
                    if (needsToRefresh) {
                        invalidate();
                    }
                }
            });

    public NotificationBackgroundView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mDontModifyCorners = getResources().getBoolean(R.bool.config_clipNotificationsToOutline);
        mDefaultBlurRadius = getResources().getDimensionPixelSize(
                R.dimen.notification_background_blur_radius);
        mDefaultCornerRadius = getResources().getDimensionPixelSize(
                R.dimen.notification_corner_radius);
        mSmallCornerRadius = getResources().getDimension(
                R.dimen.notification_corner_radius_small);
        mLightColoredStatefulColors = getResources().getColorStateList(
                R.color.notification_state_color_light);
        mDarkColoredStatefulColors = getResources().getColorStateList(
                R.color.notification_state_color_dark);
        mNormalColor = SurfaceEffectColors.surfaceEffect1(getContext());
        mBlurRadius = getResources().getDimensionPixelSize(
                R.dimen.notification_background_blur_radius);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();

        createBlurDrawableIfNull();
        updateBlurDrawableVisibility();
        YasKacaState.addStateChangeListener(mKacaStateListener);
        if (mBackgroundBlurDrawable != null && isBlurEligibleView()) {
            attachBlurPreDraw();
            YasKacaState.INSTANCE.addSuppressShadeGlassListener(mSuppressGlassListener);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        YasKacaState.removeStateChangeListener(mKacaStateListener);
        detachBlurPreDraw();
        YasKacaState.INSTANCE.removeSuppressShadeGlassListener(mSuppressGlassListener);
        if (mOnAttachStateChangeListener != null) {
            removeOnAttachStateChangeListener(mOnAttachStateChangeListener);
            mOnAttachStateChangeListener = null;
        }
        applyBlurDrawableState(false, 0, 0);
        if (mBackgroundBlurDrawable != null) {
            mBackgroundBlurDrawable.setVisible(false /* visible */, false /* restart */);
            mBackgroundBlurDrawable.setCallback(null);
            mBackgroundBlurDrawable = null;
            mAppliedBlurRadius = -1;
            mAppliedBlurAlpha = -1;
            mAppliedBlurVisible = false;
        }
        if (mBlurDrawable != null) {
            // Setting the blur drawable to invisible so that BackgroundBlurDrawable.Aggregator
            // stops holding a reference to this drawable in order to be garbage collected.
            mBlurDrawable.setVisible(false /* visible */, false /* restart */);
        }
        mBlurDrawable = null;

        super.onDetachedFromWindow();
    }

    private void onYasKacaStateChanged() {
        mLastAppliedStyle = YasKacaState.qsConfig.getStyle();
        if (!isColorOsStyle()) {
            mColorOsAgslRenderer = null;
        }
        final boolean wantKacaGlass =
                YasKacaState.isGlassSurface && !YasKacaState.blurDisabled && isBlurEligibleView();
        setBlurBackgroundEnabled(wantKacaGlass);
        if (mBackgroundBlurDrawable != null) {
            mBackgroundBlurDrawable.setColor(
                    resolveGlassBlurTint(mTintColor != 0 ? mTintColor : mNormalColor));
        }
        if (!YasKacaState.qsConfig.isCustomSkinActive()) {
            Arrays.fill(mYasSkinCornerRadii, 0f);
        }
        updateBackgroundRadii();
        syncBlurState();
        invalidate();
    }

    private boolean isBlurEligibleView() {
        // Never attach blur to the unused legacy `backgroundDimmed` sibling in
        // status_bar_notification_row.xml — it sits directly on top of `backgroundNormal` with
        // cornerRadius=0 and would overwrite rounded Liquid Glass with a rectangular kSrc box!
        return getId() != R.id.backgroundDimmed;
    }

    private float computeEffectiveAlpha() {
        float alpha = (mDrawableAlpha / 255.0f) * getAlpha();
        if (alpha <= 0.01f) {
            return 0f;
        }
        ViewParent p = getParent();
        for (int depth = 0; depth < 4 && p instanceof View; depth++) {
            final View pv = (View) p;
            alpha *= pv.getAlpha();
            if (alpha <= 0.01f) {
                return 0f;
            }
            p = pv.getParent();
        }
        return Math.min(1f, alpha);
    }

    private void syncBlurState() {
        if (mBackgroundBlurDrawable == null) {
            return;
        }
        if (!isBlurEligibleView() || !isAttachedToWindow() || !isShown()
                || !YasKacaState.isGlassSurface
                || YasKacaState.blurDisabled || YasKacaState.suppressShadeGlass) {
            applyBlurDrawableState(false, 0, 0);
            return;
        }
        final float clipTop = Math.max(mClipTopAmount, mTopOverlap);
        final int clipBottom = Math.max(mClipBottomAmount, mBottomOverlap);
        final boolean hasArea =
                (clipTop + clipBottom + 4) < getActualHeight() && getActualWidth() > 4;
        final float effAlpha = hasArea ? computeEffectiveAlpha() : 0f;
        final int alphaInt = Math.round(effAlpha * 255f);
        final boolean onScreen = hasArea && alphaInt > 2
                && getGlobalVisibleRect(mVisibleRect)
                && mVisibleRect.width() >= 8 && mVisibleRect.height() >= 8;
        final int targetRadius;
        if (!onScreen) {
            targetRadius = 0;
        } else if (YasKacaState.shadeBlurRadius > 0) {
            // Match shade radius so SkiaRenderEngine reuses the backdrop pyramid (0 extra pass).
            targetRadius = YasKacaState.shadeBlurRadius;
        } else if (isIos27Style()) {
            // iOS 27 CoverSheet keeps full-window blur = 0 while notifications float directly over
            // the crisp Lock Screen wallpaper; use standalone frosted LockScreenNotificationsRecipe.
            targetRadius = mDefaultBlurRadius;
        } else if (YasKacaState.isBackdropActive && YasKacaState.isShadeExpanding) {
            // Avoid 0 -> 25dp -> 1px flash on the first touch frame of pulling down the shade.
            targetRadius = 0;
        } else {
            // Lockscreen, HUN over app, or backdrop=OFF.
            targetRadius = mDefaultBlurRadius;
        }
        applyBlurDrawableState(targetRadius > 0 && alphaInt > 2, targetRadius, alphaInt);
    }

    private void applyBlurDrawableState(boolean visible, int radius, int alphaInt) {
        if (mBackgroundBlurDrawable == null) {
            return;
        }
        if (visible) {
            final boolean radiusChanged = !mAppliedBlurVisible
                    || radius == 0 || Math.abs(mAppliedBlurRadius - radius) >= 4;
            if (radiusChanged && mAppliedBlurRadius != radius) {
                mBackgroundBlurDrawable.setBlurRadius(radius);
                mAppliedBlurRadius = radius;
            }
            final boolean alphaChanged = !mAppliedBlurVisible
                    || alphaInt == 0 || alphaInt == 255
                    || Math.abs(mAppliedBlurAlpha - alphaInt) >= 8;
            if (alphaChanged && mAppliedBlurAlpha != alphaInt) {
                mBackgroundBlurDrawable.setAlpha(alphaInt);
                mAppliedBlurAlpha = alphaInt;
            }
            if (!mAppliedBlurVisible) {
                mBackgroundBlurDrawable.setVisible(true, false);
                mAppliedBlurVisible = true;
                invalidate();
            }
        } else {
            if (mAppliedBlurVisible) {
                mBackgroundBlurDrawable.setVisible(false, false);
                mAppliedBlurVisible = false;
                invalidate();
            }
            if (mAppliedBlurRadius != 0) {
                mBackgroundBlurDrawable.setBlurRadius(0);
                mAppliedBlurRadius = 0;
            }
        }
    }

    private void attachBlurPreDraw() {
        if (mPreDrawAttached) {
            return;
        }
        final ViewTreeObserver vto = getViewTreeObserver();
        if (vto.isAlive()) {
            vto.addOnPreDrawListener(mBlurPreDrawListener);
            mPreDrawAttached = true;
        }
    }

    private void detachBlurPreDraw() {
        if (!mPreDrawAttached) {
            return;
        }
        final ViewTreeObserver vto = getViewTreeObserver();
        if (vto.isAlive()) {
            vto.removeOnPreDrawListener(mBlurPreDrawListener);
        }
        mPreDrawAttached = false;
    }

    @Override
    public void onTargetVisibilityChanged(boolean targetVisible) {
        if (NotificationAddXOnHoverToDismiss.isUnexpectedlyInLegacyMode()) {
            return;
        }

        if (mDrawDismissButtonCutout != targetVisible) {
            mDrawDismissButtonCutout = targetVisible;
            invalidate();
        }
    }

    private boolean isColorOsStyle() {
        return "coloros".equals(YasKacaState.qsConfig.getStyle());
    }

    private boolean isIos27Style() {
        return "ios27".equals(YasKacaState.qsConfig.getStyle());
    }

    private boolean isDarkTheme() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private void drawColorOsAgslGlass(Canvas canvas, Rect bounds, boolean hasBlur) {
        if (bounds == null || !canvas.isHardwareAccelerated()) {
            return;
        }
        if (mColorOsAgslRenderer == null) {
            mColorOsAgslRenderer = new ColorOsAgslViewRenderer();
        }
        final float density = getResources().getDisplayMetrics().density;
        final float fallbackOuterR = 24f * density;
        final boolean isChildInGroup =
                (getParent() instanceof ExpandableNotificationRow row) && row.isChildInGroup();
        float topR = mYasSkinCornerRadii[0];
        float bottomR = mYasSkinCornerRadii[4];
        if (!isChildInGroup && topR <= 0.5f && bottomR <= 0.5f) {
            topR = fallbackOuterR;
            bottomR = fallbackOuterR;
        }
        final float rawOpacity = mDrawableAlpha / 255f;
        final float opacity = Float.isFinite(rawOpacity)
                ? Math.max(0f, Math.min(1f, rawOpacity)) : 1f;
        mColorOsAgslRenderer.draw(
                canvas,
                bounds.left,
                bounds.top,
                bounds.right,
                bounds.bottom,
                Float.isFinite(topR) ? topR : fallbackOuterR,
                Float.isFinite(bottomR) ? bottomR : fallbackOuterR,
                opacity,
                isDarkTheme(),
                hasBlur,
                Float.isFinite(density) ? density : 1f);
    }

    private void drawStatefulOverlay(Canvas canvas, Rect bounds) {
        if (bounds != null && mBackground instanceof LayerDrawable ld
                && ld.getNumberOfLayers() > 1) {
            final Drawable statefulLayer = ld.getDrawable(1);
            statefulLayer.setBounds(bounds);
            statefulLayer.draw(canvas);
        }
    }

    private void drawHyperOsGlassRim(Canvas canvas, Rect bounds) {
        if (bounds == null || !YasKacaState.qsConfig.isCustomSkinActive() || isColorOsStyle()) {
            return;
        }
        final float density = getResources().getDisplayMetrics().density;
        final float strokePx = Math.max(1f, 1.0f * (Float.isFinite(density) ? density : 1f));
        final float half = strokePx * 0.5f;
        mHyperOsRimRect.set(
                bounds.left + half,
                bounds.top + half,
                bounds.right - half,
                bounds.bottom - half);
        if (mHyperOsRimRect.width() <= 0f || mHyperOsRimRect.height() <= 0f) {
            return;
        }
        final boolean allZero = mYasSkinCornerRadii[0] == 0f && mYasSkinCornerRadii[2] == 0f
                && mYasSkinCornerRadii[4] == 0f && mYasSkinCornerRadii[6] == 0f;
        mHyperOsRimPath.reset();
        if (allZero) {
            final float r = 24f * (Float.isFinite(density) ? density : 1f);
            mHyperOsRimPath.addRoundRect(mHyperOsRimRect, r, r, Path.Direction.CW);
        } else {
            mHyperOsRimPath.addRoundRect(mHyperOsRimRect, mYasSkinCornerRadii, Path.Direction.CW);
        }
        mHyperOsRimPaint.setStyle(Paint.Style.STROKE);
        mHyperOsRimPaint.setStrokeWidth(strokePx);
        mHyperOsRimPaint.setColor(isDarkTheme() ? 0x4DFFFFFF : 0x59FFFFFF);
        canvas.drawPath(mHyperOsRimPath, mHyperOsRimPaint);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!isBlurEligibleView() && YasKacaState.qsConfig.isCustomSkinActive()) {
            return;
        }
        final String curStyle = YasKacaState.qsConfig.getStyle();
        if (!Objects.equals(mLastAppliedStyle, curStyle)) {
            mLastAppliedStyle = curStyle;
            if (!isColorOsStyle()) {
                mColorOsAgslRenderer = null;
            }
            if (!YasKacaState.qsConfig.isCustomSkinActive()) {
                Arrays.fill(mYasSkinCornerRadii, 0f);
            }
            if (mBackgroundBlurDrawable != null) {
                mBackgroundBlurDrawable.setColor(
                        resolveGlassBlurTint(mTintColor != 0 ? mTintColor : mNormalColor));
            }
            updateBackgroundRadii();
        }
        final boolean isColorOs = isColorOsStyle();
        final boolean wantKacaGlass =
                YasKacaState.isGlassSurface && !YasKacaState.blurDisabled && isBlurEligibleView();
        if (wantKacaGlass) {
            if (mBackgroundBlurDrawable == null && isAttachedToWindow()) {
                setBlurBackgroundEnabled(true);
            }
            if (mBackgroundBlurDrawable != null) {
                syncBlurState();
            }
        } else if (mBackgroundBlurDrawable != null) {
            setBlurBackgroundEnabled(false);
        }

        float clipTop = Math.max(mClipTopAmount, mTopOverlap);
        int clipBottomAmount = Math.max(mClipBottomAmount, mBottomOverlap);
        if (clipTop + clipBottomAmount < getActualHeight() || mExpandAnimationRunning) {
            canvas.save();
            if (!mExpandAnimationRunning) {
                canvas.clipRect(0, clipTop, getWidth(),
                        getActualHeight() - clipBottomAmount);
            }

            if (!NotificationAddXOnHoverToDismiss.isEnabled()) {
                if (isColorOs && canvas.isHardwareAccelerated()) {
                    final Rect bounds = calculateBackgroundBoundsInLegacyMode();
                    final boolean hasBlur = mBackgroundBlurDrawable != null && mAppliedBlurVisible;
                    if (hasBlur) {
                        mBackgroundBlurDrawable.setBounds(bounds);
                        mBackgroundBlurDrawable.draw(canvas);
                    }
                    drawColorOsAgslGlass(canvas, bounds, hasBlur);
                    drawStatefulOverlay(canvas, bounds);
                } else if (mBackgroundBlurDrawable != null && mAppliedBlurVisible) {
                    Rect bounds = calculateBackgroundBoundsInLegacyMode();
                    mBackgroundBlurDrawable.setBounds(bounds);
                    mBackgroundBlurDrawable.draw(canvas);
                    drawHyperOsGlassRim(canvas, bounds);
                    drawStatefulOverlay(canvas, bounds);
                } else if (mBackground != null) {
                    Rect bounds = calculateBackgroundBoundsInLegacyMode();
                    if (isLockscreenBlurForNotificationsEnabled() && mBlurDrawable != null
                            && mShouldBlurBehind) {
                        mBlurDrawable.setBounds(bounds.left, bounds.top, bounds.right,
                                bounds.bottom);
                        updateBlurDrawableCornerRadii();
                        mBlurDrawable.draw(canvas);
                    }

                    mBackground.setBounds(bounds);
                    mBackground.draw(canvas);
                }
                canvas.restore();
                return;
            }

            Rect backgroundBounds = null;
            if (mBackground != null || mDrawDismissButtonCutout
                    || (mBackgroundBlurDrawable != null && mAppliedBlurVisible)
                    || isColorOs) {
                backgroundBounds = calculateBackgroundBounds();
            }

            if (mDrawDismissButtonCutout) {
                canvas.clipPath(calculateDismissButtonCutoutPath(backgroundBounds));
            }
            if (isColorOs && canvas.isHardwareAccelerated()) {
                final boolean hasBlur = mBackgroundBlurDrawable != null && mAppliedBlurVisible;
                if (hasBlur) {
                    mBackgroundBlurDrawable.setBounds(backgroundBounds);
                    mBackgroundBlurDrawable.draw(canvas);
                }
                drawColorOsAgslGlass(canvas, backgroundBounds, hasBlur);
                drawStatefulOverlay(canvas, backgroundBounds);
            } else if (mBackgroundBlurDrawable != null && mAppliedBlurVisible) {
                mBackgroundBlurDrawable.setBounds(backgroundBounds);
                mBackgroundBlurDrawable.draw(canvas);
                drawHyperOsGlassRim(canvas, backgroundBounds);
                drawStatefulOverlay(canvas, backgroundBounds);
            } else {
                if (isLockscreenBlurForNotificationsEnabled() && mBlurDrawable != null
                        && mShouldBlurBehind) {
                    mBlurDrawable.setBounds(backgroundBounds);
                    updateBlurDrawableCornerRadii();
                    mBlurDrawable.draw(canvas);
                }
                if (mBackground != null) {
                    mBackground.setBounds(backgroundBounds);
                    mBackground.draw(canvas);
                }
            }

            canvas.restore();
        }
    }

    @Override
    public void onParentAlphaChanged(float alpha) {
        mAlphaPropagationHelper.setParentAlpha(alpha);
    }

    private Path calculateDismissButtonCutoutPath(Rect backgroundBounds) {
        // TODO(b/365585705): Adapt to RTL after the UX design is finalized.

        NotificationAddXOnHoverToDismiss.isUnexpectedlyInLegacyMode();

        Path path = new Path();

        final int left = backgroundBounds.left;
        final int right = backgroundBounds.right;
        final int top = backgroundBounds.top;
        final int bottom = backgroundBounds.bottom;

        // Generate the path clockwise from the left-top corner.
        path.moveTo(left, top);
        path.lineTo(right - 2 * convexR - concaveR, top);
        path.quadTo(right - convexR - concaveR, top, right - convexR - concaveR,
                top + convexR);
        path.quadTo(right - convexR - concaveR, top + convexR + concaveR, right - convexR,
                top + convexR + concaveR);
        path.quadTo(right, top + convexR + concaveR, right, top + 2 * convexR + concaveR);
        path.lineTo(right, bottom);
        path.lineTo(left, bottom);
        path.lineTo(left, top);

        return path;
    }

    private Rect calculateBackgroundBounds() {
        NotificationAddXOnHoverToDismiss.isUnexpectedlyInLegacyMode();

        int top = 0;
        int bottom = getActualHeight();
        if (mBottomIsRounded
                && mBottomAmountClips
                && !mExpandAnimationRunning) {
            bottom -= Math.max(mClipBottomAmount, mBottomOverlap);
        }
        final boolean alignedToRight = isAlignedToRight();
        final int width = getWidth();
        final int actualWidth = getActualWidth();

        int left = alignedToRight ? width - actualWidth : 0;
        int right = alignedToRight ? width : actualWidth;

        if (mExpandAnimationRunning) {
            // Horizontally center this background view inside of the container
            left = (int) ((width - actualWidth) / 2.0f);
            right = (int) (left + actualWidth);
        }

        return new Rect(left, top, right, bottom);
    }

    /**
     * @return Whether the background view should be right-aligned. This only matters if the
     * actualWidth is different than the full (measured) width. In other words, this is used to
     * define the short-shelf alignment.
     */
    protected boolean isAlignedToRight() {
        return isLayoutRtl();
    }

    private Rect calculateBackgroundBoundsInLegacyMode() {
        NotificationAddXOnHoverToDismiss.assertInLegacyMode();

        int top = 0;
        int bottom = getActualHeight();
        if (mBottomIsRounded
                && mBottomAmountClips
                && !mExpandAnimationRunning) {
            bottom -= Math.max(mClipBottomAmount, mBottomOverlap);
        }

        final boolean alignedToRight = isAlignedToRight();
        final int width = getWidth();
        final int actualWidth = getActualWidth();

        int left = alignedToRight ? width - actualWidth : 0;
        int right = alignedToRight ? width : actualWidth;

        if (mExpandAnimationRunning) {
            // Horizontally center this background view inside of the container
            left = (int) ((width - actualWidth) / 2.0f);
            right = (int) (left + actualWidth);
        }

        return new Rect(left, top, right, bottom);
    }

    @Override
    protected boolean verifyDrawable(Drawable who) {
        return super.verifyDrawable(who) || who == mBackground || who == mBackgroundBlurDrawable;
    }

    @Override
    protected void drawableStateChanged() {
        setState(getDrawableState());
        // Force a redraw to clear the focus ring when focus is lost.
        invalidate();
    }

    @Override
    public void drawableHotspotChanged(float x, float y) {
        if (mBackground != null) {
            mBackground.setHotspot(x, y);
        }
    }

    public void setShouldBlurBehind(boolean shouldBlurBehind) {
        if (!isLockscreenBlurForNotificationsEnabled() || mShouldBlurBehind == shouldBlurBehind) {
            return;
        }

        mShouldBlurBehind = shouldBlurBehind;

        if (isAttachedToWindow()) {
            createBlurDrawableIfNull();
            updateBlurDrawableVisibility();
        }
    }

    private void createBlurDrawableIfNull() {
        if (mShouldBlurBehind && mBlurDrawable == null) {
            mBlurDrawable = getViewRootImpl().createBackgroundBlurDrawable();
            mBlurDrawable.setBlurRadius(mBlurRadius);
            mBlurDrawable.setXfermode(null);
            updateBackgroundRadii();
            mBlurDrawable.setVisible(false, false);
            mBlurDrawable.setAlpha(mBlurDrawableAlpha);
        }
    }

    private void updateBlurDrawableVisibility() {
        if (mBlurDrawable != null) {
            // If we don't need to render blur, making the drawable invisible will stop ViewRootImpl
            // from dispatching its bounds to SF.
            mBlurDrawable.setVisible(mShouldBlurBehind, false);
            if (!mShouldBlurBehind) {
                mBlurDrawable.setBounds(0, 0, 0, 0);
            } else {
                // TODO(b/549753760): Best thing we can do right now to fetch the blur drawable
                // bounds to send to SF when it becomes visible. BackgroundBlurDrawble stops
                // tracking its position when it's made invisible. We should change that logic in
                // the future to continue tracking, while only dispatching when it's visible, but
                // for now this is the best we can do.
                invalidate();
            }
        }
    }

    private void updateFocusRingAppearanceIfFocused(@Nullable FocusRingDrawable focusRingDrawable) {
        if (focusRingDrawable != null && mFocused) {
            focusRingDrawable.updateFocusRingShapeAppearanceFromWrappedDrawable();
        }
    }

    /**
     * Stateful colors are colors that will overlay on the notification original color when one of
     * hover states, pressed states or other similar states is activated.
     */
    private void setStatefulColors() {
        Drawable statefulLayer = getStatefulBackgroundLayer();
        if (statefulLayer == null) {
            return;
        }
        if (mTintColor != mNormalColor) {
            ColorStateList newColor = ContrastColorUtil.isColorDark(mTintColor)
                    ? mDarkColoredStatefulColors : mLightColoredStatefulColors;
            ((GradientDrawable) statefulLayer.mutate()).setColor(newColor);
        }
    }

    /**
     * Sets a background drawable. As we need to change our bounds independently of layout, we need
     * the notion of a background independently of the regular View background..
     */
    public void setCustomBackground(Drawable background) {
        if (mBackground != null) {
            mBackground.setCallback(null);
            unscheduleDrawable(mBackground);
        }
        mBackground = background;
        mRippleColor = null;
        mBackground.mutate();
        if (mBackground != null) {
            mBackground.setCallback(this);
            setTint(mTintColor);
        }
        if (mBackground instanceof RippleDrawable) {
            ((RippleDrawable) mBackground).setForceSoftware(true);
        }
        updateBackgroundRadii();
        invalidate();
    }

    public void setCustomBackground(int drawableResId) {
        final Drawable d = mContext.getDrawable(drawableResId);
        setCustomBackground(d);
    }

    /**
     * Update whether this view should allow a blurred background or not.
     *
     * @param enabled - If true, queues creation of a {BackgroundBlurDrawable}. If false, removes
     *     any reference to a blurred drawable.
     */
    private int resolveGlassBlurTint(int color) {
        if (!YasKacaState.isGlassSurface) {
            return color;
        }
        if (isColorOsStyle()) {
            // ColorOS 16 draws its optical fill and dual-pole rim in the AGSL RuntimeShader pass;
            // keep the hardware blur layer transparent so it does not muddy the AGSL tint.
            return Color.TRANSPARENT;
        }
        if (isIos27Style()) {
            // Baked iOS 27 LockScreenNotificationsRecipe (EXACT_GLASS_RECIPES.md §2.7): legible
            // frosted fill so white/dark notification text stays crisp over bright wallpapers.
            final int iosFill = isDarkTheme() ? 0x8012151C : 0xADF5F7FA;
            return iosFill;
        }
        // Keep a subtle translucent tint (~11%, matching QS glass tiles) so Kaca's refractive
        // bevel, CIE dispersion, and dual-lobe specular rim shine crisply on every notification.
        final int cappedAlpha = Math.min(Color.alpha(color), 28);
        return ColorUtils.setAlphaComponent(color, cappedAlpha);
    }

    @Override
    protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (mBackgroundBlurDrawable != null && visibility != VISIBLE) {
            applyBlurDrawableState(false, 0, 0);
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (mBackgroundBlurDrawable != null && visibility != VISIBLE) {
            applyBlurDrawableState(false, 0, 0);
        }
    }

    @UiThread
    public void setBlurBackgroundEnabled(boolean enabled) {
        if (!isBlurEligibleView()) {
            enabled = false;
        }
        if (enabled && !YasKacaState.isGlassSurface) {
            return;
        }
        Assert.isMainThread();

        if (enabled && mBackgroundBlurDrawable == null) {
            if (mOnAttachStateChangeListener != null) {
                removeOnAttachStateChangeListener(mOnAttachStateChangeListener);
            }
            mOnAttachStateChangeListener =
                    new OnAttachStateChangeListener() {
                        @Override
                        public void onViewAttachedToWindow(View view) {
                            if (mBackgroundBlurDrawable == null) {
                                final ViewRootImpl viewRoot = view.getViewRootImpl();
                                if (viewRoot == null) {
                                    return;
                                }
                                // Register PreDraw BEFORE createBackgroundBlurDrawable() so our
                                // visibility/alpha sync runs BEFORE Aggregator snapshots regions.
                                attachBlurPreDraw();
                                mBackgroundBlurDrawable =
                                        viewRoot.createBackgroundBlurDrawable();
                                YasKacaState.INSTANCE.addSuppressShadeGlassListener(
                                        mSuppressGlassListener);
                                mAppliedBlurRadius = 0;
                                mAppliedBlurAlpha = 255;
                                mAppliedBlurVisible = false;
                                // Start hidden at radius 0; syncBlurState sets exact live radius.
                                mBackgroundBlurDrawable.setBlurRadius(0);
                                mBackgroundBlurDrawable.setVisible(false, false);
                                mBackgroundBlurDrawable.setXfermode(null);
                                mBackgroundBlurDrawable.setCallback(
                                        NotificationBackgroundView.this);
                                mBackgroundBlurDrawable.setColor(
                                        resolveGlassBlurTint(
                                                mTintColor != 0 ? mTintColor : mNormalColor));

                                updateBackgroundRadii();
                                invalidate();
                            }
                            NotificationBackgroundView.this.removeOnAttachStateChangeListener(this);
                            mOnAttachStateChangeListener = null;
                        }

                        @Override
                        public void onViewDetachedFromWindow(View view) {}
                    };
            addOnAttachStateChangeListener(mOnAttachStateChangeListener);

            if (isAttachedToWindow()) {
                mOnAttachStateChangeListener.onViewAttachedToWindow(this);
            }
        } else if (!enabled) {
            detachBlurPreDraw();
            YasKacaState.INSTANCE.removeSuppressShadeGlassListener(mSuppressGlassListener);
            if (mOnAttachStateChangeListener != null) {
                removeOnAttachStateChangeListener(mOnAttachStateChangeListener);
                mOnAttachStateChangeListener = null;
            }
            if (mBackgroundBlurDrawable != null) {
                applyBlurDrawableState(false, 0, 0);
                mBackgroundBlurDrawable.setCallback(null);
            }
            mBackgroundBlurDrawable = null;
            mAppliedBlurRadius = -1;
            mAppliedBlurAlpha = -1;
            mAppliedBlurVisible = false;
        }
    }
    public Drawable getBaseBackgroundLayer() {
        return ((LayerDrawable) mBackground).getDrawable(0);
    }

    private Drawable getStatefulBackgroundLayer() {
        Drawable layer = ((LayerDrawable) mBackground).getDrawable(1);
        if (layer instanceof DrawableWrapper wrapper) {
            return wrapper.getDrawable();
        }
        return layer;
    }

    public void setTint(int tintColor) {
        Drawable baseLayer = getBaseBackgroundLayer();
        ((GradientDrawable) baseLayer.mutate()).setColor(tintColor);
        if (mBackgroundBlurDrawable != null) {
            mBackgroundBlurDrawable.setColor(
                    resolveGlassBlurTint(tintColor != 0 ? tintColor : mNormalColor));
        }
        mTintColor = tintColor;
        setStatefulColors();
        invalidate();
    }

    public void setActualHeight(int actualHeight) {
        if (mExpandAnimationRunning) {
            return;
        }
        mActualHeight = actualHeight;
        invalidate();
    }

    private int getActualHeight() {
        if (mExpandAnimationRunning && mExpandAnimationHeight > -1) {
            return mExpandAnimationHeight;
        } else if (mActualHeight > -1) {
            return mActualHeight;
        }
        return getHeight();
    }

    public void setActualWidth(int actualWidth) {
        mActualWidth = actualWidth;
    }

    private int getActualWidth() {
        if (mExpandAnimationRunning && mExpandAnimationWidth > -1) {
            return mExpandAnimationWidth;
        } else if (mActualWidth > -1) {
            return mActualWidth;
        }
        return getWidth();
    }

    public void setClipTopAmount(int clipTopAmount) {
        mClipTopAmount = clipTopAmount;
        invalidate();
    }

    /**
     * Sets the overlap on the top of the view with other views. As a result we should clip the
     * background and content such that no overlap is visible anymore.
     * This is related to setClipTopAmount, however it is a separate way to clip which is usually
     * then combined with the clipTopAmount to take the maximum.
     */
    public void setTopOverlap(int topOverlap) {
        mTopOverlap = topOverlap;
        invalidate();
    }

    /**
     * Sets the overlap on the bottom of the view with other views. As a result we should clip the
     * background and content such that no overlap is visible anymore.
     * This is related to setClipBottomAmount, however it is a separate way to clip which is usually
     * then combined with the clipBottomAmount to take the maximum.
     */
    public void setBottomOverlap(int bottomOverlap) {
        mBottomOverlap = bottomOverlap;
        invalidate();
    }

    public void setClipBottomAmount(int clipBottomAmount) {
        mClipBottomAmount = clipBottomAmount;
        invalidate();
    }

    @Override
    public boolean hasOverlappingRendering() {

        // Prevents this view from creating a layer when alpha is animating.
        return false;
    }

    private boolean isFocused(int[] drawableState) {
        if (drawableState != null) {
            for (int state : drawableState) {
                if (state == android.R.attr.state_focused) {
                    return true;
                }
            }
        }
        return false;
    }

    public void setState(int[] drawableState) {
        if (mBackground != null && mBackground.isStateful()) {
            mBackground.setState(drawableState);
        }
        boolean focused = isFocused(drawableState);
        if (mFocused != focused) {
            mFocused = focused;
            updateFocusRingAppearanceIfFocused(FocusRingDrawable.find(mBackground));
        }
    }

    public void setRippleColor(int color) {
        if (mBackground instanceof RippleDrawable) {
            RippleDrawable ripple = (RippleDrawable) mBackground;
            ripple.setColor(ColorStateList.valueOf(color));
            mRippleColor = color;
        } else {
            mRippleColor = null;
        }
    }

    public void setDrawableAlpha(int drawableAlpha) {
        mDrawableAlpha = drawableAlpha;
        if (mExpandAnimationRunning) {
            return;
        }
        mBackground.setAlpha(drawableAlpha);
        syncBlurState();
        mAlphaPropagationHelper.setSelfAlpha(drawableAlpha / 255.0f);
    }

    /**
     * Sets the current top and bottom radius for this background.
     */
    public void setRadius(float topRoundness, float bottomRoundness) {
        if (topRoundness == mCornerRadii[0] && bottomRoundness == mCornerRadii[4]) {
            return;
        }
        mBottomIsRounded = bottomRoundness != 0.0f;
        mCornerRadii[0] = topRoundness;
        mCornerRadii[1] = topRoundness;
        mCornerRadii[2] = topRoundness;
        mCornerRadii[3] = topRoundness;
        mCornerRadii[4] = bottomRoundness;
        mCornerRadii[5] = bottomRoundness;
        mCornerRadii[6] = bottomRoundness;
        mCornerRadii[7] = bottomRoundness;
        updateBackgroundRadii();
    }

    public void setBottomAmountClips(boolean clips) {
        if (clips != mBottomAmountClips) {
            mBottomAmountClips = clips;
            invalidate();
        }
    }

    @VisibleForTesting
    protected boolean isBlurEnabled() {
        return mBlurDrawable != null;
    }

    private void updateBackgroundRadii() {
        final float[] activeRadii;
        final boolean isCustomSkin = YasKacaState.qsConfig.isCustomSkinActive();
        final boolean isColorOs = isColorOsStyle();
        final boolean isHyperOs = "hyperos4".equals(YasKacaState.qsConfig.getStyle());
        final boolean isIos27 = isIos27Style();
        final boolean isChildInGroup =
                (getParent() instanceof ExpandableNotificationRow row) && row.isChildInGroup();
        final float density = getResources().getDisplayMetrics().density;
        // Baked NCNotificationShortLookView (0x22618e99c): uniform 23.5pt (~24.5dp) outer corners.
        final float targetOuterR = (isIos27 ? 24.5f : 24f) * density;
        if (isCustomSkin) {
            final float scale = mDefaultCornerRadius > 0f ? (targetOuterR / mDefaultCornerRadius) : 1f;
            for (int i = 0; i < mCornerRadii.length; i++) {
                final float r = mCornerRadii[i];
                if (r <= 0.5f) {
                    mYasSkinCornerRadii[i] =
                            (isHyperOs || (isIos27 && !isChildInGroup)) ? targetOuterR : 0f;
                } else if (r <= mSmallCornerRadius + 0.5f) {
                    mYasSkinCornerRadii[i] =
                            (((isColorOs || isIos27) && !isChildInGroup) || isHyperOs)
                                    ? targetOuterR
                                    : r;
                } else {
                    mYasSkinCornerRadii[i] = r * scale;
                }
            }
            activeRadii = mYasSkinCornerRadii;
        } else {
            activeRadii = mCornerRadii;
        }
        if (mBackgroundBlurDrawable != null) {
            final boolean allZero = activeRadii[0] == 0f && activeRadii[2] == 0f
                    && activeRadii[4] == 0f && activeRadii[6] == 0f;
            if (allZero) {
                mBackgroundBlurDrawable.setCornerRadius(
                        isCustomSkin ? targetOuterR : mDefaultCornerRadius);
            } else {
                mBackgroundBlurDrawable.setCornerRadius(
                        activeRadii[0], activeRadii[1], activeRadii[2], activeRadii[3],
                        activeRadii[4], activeRadii[5], activeRadii[6], activeRadii[7]);
            }
        }
        if (mDontModifyCorners) {
            return;
        }
        if (mBackground instanceof LayerDrawable layerDrawable) {
            final boolean drawStroke = isCustomSkin && !isColorOs && (!isChildInGroup || isHyperOs);
            final int strokePx = drawStroke
                    ? Math.max(1, Math.round(1.0f * density))
                    : 0;
            final int strokeColor = isDarkTheme() ? 0x4DFFFFFF : 0x59FFFFFF;
            int numberOfLayers = layerDrawable.getNumberOfLayers();
            for (int i = 0; i < numberOfLayers; i++) {
                Drawable layer = layerDrawable.getDrawable(i);
                Drawable drawable =
                        layer instanceof DrawableWrapper
                                ? ((DrawableWrapper) layer).getDrawable()
                                : layer;
                if (drawable instanceof GradientDrawable gradient) {
                    gradient.setCornerRadii(activeRadii);
                    if (i == 0) {
                        if (drawStroke) {
                            gradient.setStroke(strokePx, strokeColor);
                        } else {
                            gradient.setStroke(0, 0);
                        }
                    }
                    if (layer instanceof FocusRingDrawable focusRingDrawable) {
                        updateFocusRingAppearanceIfFocused(focusRingDrawable);
                    }
                }
            }
        }
        updateBlurDrawableCornerRadii();
    }

    private void updateBlurDrawableCornerRadii() {
        if (mBlurDrawable != null && mShouldBlurBehind) {
            final float[] activeRadii =
                    YasKacaState.qsConfig.isCustomSkinActive() ? mYasSkinCornerRadii : mCornerRadii;
            mBlurDrawable.setCornerRadius(activeRadii[0], activeRadii[1],
                    activeRadii[2], activeRadii[3], activeRadii[4], activeRadii[5],
                    activeRadii[6], activeRadii[7]);
        }
    }
    /** Set the current expand animation size. */
    public void setExpandAnimationSize(int width, int height) {
        mExpandAnimationHeight = height;
        mExpandAnimationWidth = width;
        invalidate();
    }

    public void setExpandAnimationRunning(boolean running) {
        mExpandAnimationRunning = running;
        if (mBackground instanceof LayerDrawable) {
            GradientDrawable gradientDrawable =
                    (GradientDrawable) ((LayerDrawable) mBackground).getDrawable(0);
            // Speed optimization: disable AA if transfer mode is not SRC_OVER. AA is not easy to
            // spot during animation anyways.
            gradientDrawable.setAntiAlias(!running);
        }
        if (!mExpandAnimationRunning) {
            setDrawableAlpha(mDrawableAlpha);
        }
        invalidate();
    }

    @Override
    public void dump(PrintWriter pw, @NonNull String[] args) {
        pw.println("mDontModifyCorners: " + mDontModifyCorners);
        pw.println("mClipTopAmount: " + mClipTopAmount);
        pw.println("mClipBottomAmount: " + mClipBottomAmount);
        pw.println("mTopOverlap: " + mTopOverlap);
        pw.println("mBottomOverlap: " + mBottomOverlap);
        pw.println("mCornerRadii: " + Arrays.toString(mCornerRadii));
        pw.println("mBottomIsRounded: " + mBottomIsRounded);
        pw.println("mBottomAmountClips: " + mBottomAmountClips);
        pw.println("mActualWidth: " + mActualWidth);
        pw.println("mActualHeight: " + mActualHeight);
        pw.println("mTintColor: " + hexColorString(mTintColor));
        pw.println("mRippleColor: " + hexColorString(mRippleColor));
        pw.println("mBackground: " + DrawableDumpKt.dumpToString(mBackground));
        pw.println("mBlurDrawable: " + DrawableDumpKt.dumpToString(mBlurDrawable));
    }

    /** create a concise dump of this view's colors */
    public String toDumpString() {
        return "<NotificationBackgroundView"
                + " tintColor=" + hexColorString(mTintColor)
                + " rippleColor=" + hexColorString(mRippleColor)
                + " bgColor=" + DrawableDumpKt.getSolidColor(mBackground)
                + " blurEnabled=" + (mBlurDrawable != null)
                + ">";

    }
}
