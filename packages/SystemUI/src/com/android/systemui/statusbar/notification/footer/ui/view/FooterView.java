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
 * limitations under the License.
 */

package com.android.systemui.statusbar.notification.footer.ui.view;

import static android.graphics.PorterDuff.Mode.SRC_ATOP;

import static com.android.systemui.Flags.notificationFooterBackgroundTintOptimization;
import static com.android.systemui.Flags.notificationShadeBlur;
import static com.android.systemui.util.ColorUtilKt.hexColorString;

import android.annotation.ColorInt;
import android.annotation.DrawableRes;
import android.annotation.StringRes;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.AttributeSet;
import android.util.IndentingPrintWriter;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.android.internal.graphics.ColorUtils;
import com.android.systemui.common.shared.colors.SurfaceEffectColors;
import com.android.systemui.dump.util.DumpUtilsKt;
import com.android.systemui.res.R;
import com.android.systemui.scene.shared.flag.SceneContainerFlag;
import com.android.systemui.statusbar.notification.ColorUpdateLogger;
import com.android.systemui.statusbar.notification.row.FooterViewButton;
import com.android.systemui.statusbar.notification.row.StackScrollerDecorView;
import com.android.systemui.statusbar.notification.stack.AnimationProperties;
import com.android.systemui.statusbar.notification.stack.ExpandableViewState;
import com.android.systemui.statusbar.notification.stack.ViewState;
import com.android.systemui.util.DrawableDumpKt;

import java.io.PrintWriter;
import java.util.function.Consumer;

public class FooterView extends StackScrollerDecorView {
    private FooterViewButton mClearAllButton;
    private FooterViewButton mSettingsButton;
    private FooterViewButton mHistoryButton;
    private boolean mShouldBeHidden;
    private boolean mIsBlurSupported;
    private boolean mSettingsButtonVisible;
    private boolean mHistoryButtonVisible;
    private boolean mStockClearAllCaptured;
    private int mStockClearAllPaddingLeft;
    private int mStockClearAllPaddingTop;
    private int mStockClearAllPaddingRight;
    private int mStockClearAllPaddingBottom;
    private int mStockClearAllMinWidth;
    private int mStockClearAllMinHeight;
    private int mStockClearAllGravity;
    private boolean mUpdatingKacaState;
    private final Runnable mKacaStateListener = () -> {
        if (mUpdatingKacaState) return;
        mUpdatingKacaState = true;
        try {
            updateColors();
            updateContent();
        } finally {
            mUpdatingKacaState = false;
        }
    };

    // Footer label
    private TextView mSeenNotifsFooterTextView;

    private @StringRes int mClearAllButtonTextId;
    private @StringRes int mClearAllButtonDescriptionId;
    private @StringRes int mMessageStringId;
    private @DrawableRes int mMessageIconId;

    private OnClickListener mClearAllButtonClickListener;

    public FooterView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    protected View findContentView() {
        return findViewById(R.id.content);
    }

    @Override
    protected View findSecondaryView() {
        return findViewById(R.id.dismiss_text);
    }

    @Override
    protected void finalizeSecondaryViewVisibilityAfterAnimation() {
        if (!isSecondaryVisible() && mSecondaryView != null
                && mSecondaryView.getVisibility() != View.INVISIBLE) {
            mSecondaryView.setVisibility(View.INVISIBLE);
        }
    }

    /** Whether the "Clear all" button is currently visible. */
    public boolean isClearAllButtonVisible() {
        return isSecondaryVisible();
    }

    /** See {@link this#setClearAllButtonVisible(boolean, boolean, Consumer)}. */
    public void setClearAllButtonVisible(boolean visible, boolean animate) {
        setClearAllButtonVisible(visible, animate, /* onAnimationEnded = */ null);
    }

    /** Set the visibility of the Settings button to {@code visible}. */
    public void setSettingsButtonVisible(boolean visible) {
        mSettingsButtonVisible = visible;
        if (com.android.systemui.yasvara.theme.YasKacaState.qsConfig.isCustomSkinActive()) {
            mSettingsButton.setVisibility(View.GONE);
            return;
        }
        mSettingsButton.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /** Set the visibility of the History button to {@code visible}. */
    public void setHistoryButtonVisible(boolean visible) {
        mHistoryButtonVisible = visible;
        if (com.android.systemui.yasvara.theme.YasKacaState.qsConfig.isCustomSkinActive()) {
            mHistoryButton.setVisibility(View.GONE);
            return;
        }
        mHistoryButton.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /**
     * Set the visibility of the "Clear all" button to {@code visible}. Animate the change if
     * {@code animate} is true.
     */
    public void setClearAllButtonVisible(boolean visible, boolean animate,
            Consumer<Boolean> onAnimationEnded) {
        setSecondaryVisible(visible, animate, onAnimationEnded);
        if (mClearAllButton != null) {
            mClearAllButton.setFocusable(visible);
        }
    }

    /** See {@link this#setShouldBeHidden} below. */
    public boolean shouldBeHidden() {
        return mShouldBeHidden;
    }

    /**
     * Whether this view's visibility should be set to INVISIBLE. Note that this is different from
     * the {@link StackScrollerDecorView#setVisible} method, which in turn handles visibility
     * transitions between VISIBLE and GONE.
     */
    public void setShouldBeHidden(boolean hide) {
        mShouldBeHidden = hide;
    }

    @Override
    public void dump(PrintWriter pwOriginal, String[] args) {
        IndentingPrintWriter pw = DumpUtilsKt.asIndenting(pwOriginal);
        super.dump(pw, args);
        DumpUtilsKt.withIncreasedIndent(pw, () -> {
            pw.println("visibility: " + DumpUtilsKt.visibilityString(getVisibility()));
            if (mHistoryButton != null) {
                pw.println("mHistoryButton visibility: "
                        + DumpUtilsKt.visibilityString(mHistoryButton.getVisibility()));
            }
            if (mClearAllButton != null) {
                pw.println("mClearAllButton visibility: "
                        + DumpUtilsKt.visibilityString(mClearAllButton.getVisibility()));
            }
            if (mSettingsButton != null) {
                pw.println("mSettingsButton visibility: "
                        + DumpUtilsKt.visibilityString(mSettingsButton.getVisibility()));
            }
            if (mSeenNotifsFooterTextView != null) {
                pw.println("mSeenNotifsFooterTextView visibility: "
                        + DumpUtilsKt.visibilityString(mSeenNotifsFooterTextView.getVisibility()));
            }
        });
    }

    /** Set the text label for the "Clear all" button. */
    public void setClearAllButtonText(@StringRes int textId) {
        if (mClearAllButtonTextId == textId) {
            return; // nothing changed
        }
        mClearAllButtonTextId = textId;
        updateClearAllButtonText();
    }

    private void updateClearAllButtonText() {
        if (com.android.systemui.yasvara.theme.YasKacaState.qsConfig.isCustomSkinActive()) {
            final boolean isIos27 = "ios27".equals(
                    com.android.systemui.yasvara.theme.YasKacaState.qsConfig.getStyle());
            mClearAllButton.setText(isIos27 ? "Clear" : "\u2715");
            return;
        }
        if (mClearAllButtonTextId == 0) {
            return; // not initialized yet
        }
        mClearAllButton.setText(getContext().getString(mClearAllButtonTextId));
    }

    /** Set the accessibility content description for the "Clear all" button. */
    public void setClearAllButtonDescription(@StringRes int contentDescriptionId) {
        if (mClearAllButtonDescriptionId == contentDescriptionId) {
            return; // nothing changed
        }
        mClearAllButtonDescriptionId = contentDescriptionId;
        updateClearAllButtonDescription();
    }

    private void updateClearAllButtonDescription() {
        if (mClearAllButtonDescriptionId == 0) {
            return; // not initialized yet
        }
        mClearAllButton.setContentDescription(getContext().getString(mClearAllButtonDescriptionId));
    }

    /** Set the string for a message to be shown instead of the buttons. */
    public void setMessageString(@StringRes int messageId) {
        if (mMessageStringId == messageId) {
            return; // nothing changed
        }
        mMessageStringId = messageId;
        updateMessageString();
    }

    private void updateMessageString() {
        if (mMessageStringId == 0) {
            return; // not initialized yet
        }
        String messageString = getContext().getString(mMessageStringId);
        mSeenNotifsFooterTextView.setText(messageString);
    }

    /** Set the icon to be shown before the message (see {@link #setMessageString(int)}). */
    public void setMessageIcon(@DrawableRes int iconId) {
        if (mMessageIconId == iconId) {
            return; // nothing changed
        }
        mMessageIconId = iconId;
        updateMessageIcon();
    }

    private void updateMessageIcon() {
        if (mMessageIconId == 0) {
            return; // not initialized yet
        }
        int unlockIconSize = getResources()
                .getDimensionPixelSize(R.dimen.notifications_unseen_footer_icon_size);
        @SuppressLint("UseCompatLoadingForDrawables")
        Drawable messageIcon = getContext().getDrawable(mMessageIconId);
        if (messageIcon != null) {
            messageIcon.setBounds(0, 0, unlockIconSize, unlockIconSize);
            mSeenNotifsFooterTextView
                    .setCompoundDrawablesRelative(messageIcon, null, null, null);
        }
    }

    @Override
    protected void onFinishInflate() {
        ColorUpdateLogger colorUpdateLogger = ColorUpdateLogger.getInstance();
        if (colorUpdateLogger != null) {
            colorUpdateLogger.logTriggerEvent("Footer.onFinishInflate()");
        }
        super.onFinishInflate();
        mClearAllButton = (FooterViewButton) findSecondaryView();
        if (mClearAllButton != null) {
            mClearAllButton.setFocusable(isClearAllButtonVisible());
            if (!mStockClearAllCaptured) {
                mStockClearAllPaddingLeft = mClearAllButton.getPaddingLeft();
                mStockClearAllPaddingTop = mClearAllButton.getPaddingTop();
                mStockClearAllPaddingRight = mClearAllButton.getPaddingRight();
                mStockClearAllPaddingBottom = mClearAllButton.getPaddingBottom();
                mStockClearAllMinWidth = mClearAllButton.getMinWidth();
                mStockClearAllMinHeight = mClearAllButton.getMinHeight();
                mStockClearAllGravity = mClearAllButton.getGravity();
                mStockClearAllCaptured = true;
            }
        }
        mSettingsButton = findViewById(R.id.settings_button);
        mHistoryButton = findViewById(R.id.history_button);
        mSeenNotifsFooterTextView = findViewById(R.id.unlock_prompt_footer);
        updateContent();
        updateColors();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        com.android.systemui.yasvara.theme.YasKacaState.addStateChangeListener(mKacaStateListener);
    }

    @Override
    protected void onDetachedFromWindow() {
        com.android.systemui.yasvara.theme.YasKacaState.removeStateChangeListener(
                mKacaStateListener);
        super.onDetachedFromWindow();
    }

    /** Show a message instead of the footer buttons. */
    public void setFooterLabelVisible(boolean isVisible) {
        // Note: hiding the buttons is handled in the FooterViewModel
        if (isVisible) {
            mSeenNotifsFooterTextView.setVisibility(View.VISIBLE);
        } else {
            mSeenNotifsFooterTextView.setVisibility(View.GONE);
        }
    }

    /** Set onClickListener for the notification settings button. */
    public void setSettingsButtonClickListener(OnClickListener listener) {
        mSettingsButton.setOnClickListener(listener);
    }

    /** Set onClickListener for the notification history button. */
    public void setHistoryButtonClickListener(OnClickListener listener) {
        mHistoryButton.setOnClickListener(listener);
    }

    /** Set onClickListener for the clear all (end) button. */
    public void setClearAllButtonClickListener(OnClickListener listener) {
        if (mClearAllButtonClickListener == listener) return;
        mClearAllButtonClickListener = listener;
        mClearAllButton.setOnClickListener(listener);
    }

    /**
     * Whether the touch is outside the Clear all button.
     */
    public boolean isOnEmptySpace(float touchX, float touchY) {
        SceneContainerFlag.assertInLegacyMode();
        return touchX < mContent.getX()
                || touchX > mContent.getX() + mContent.getWidth()
                || touchY < mContent.getY()
                || touchY > mContent.getY() + mContent.getHeight();
    }

    private void updateContent() {
        updateClearAllButtonText();
        updateClearAllButtonDescription();
        updateMessageString();
        updateMessageIcon();
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        ColorUpdateLogger colorUpdateLogger = ColorUpdateLogger.getInstance();
        if (colorUpdateLogger != null) {
            colorUpdateLogger.logTriggerEvent("Footer.onConfigurationChanged()");
        }
        super.onConfigurationChanged(newConfig);
        updateColors();
        updateContent();
    }

    /**
     * Update the text and background colors for the current color palette and night mode setting.
     */
    public void updateColors() {
        Resources.Theme theme = mContext.getTheme();
        final @ColorInt int onSurface = mContext.getColor(
                com.android.internal.R.color.materialColorOnSurface);
        // Same resource, separate drawables to prevent touch effects from showing on the wrong
        // button.
        final Drawable clearAllBg = theme.getDrawable(R.drawable.notif_footer_btn_background);
        final Drawable settingsBg = theme.getDrawable(R.drawable.notif_footer_btn_background);
        final Drawable historyBg = theme.getDrawable(R.drawable.notif_footer_btn_background);
        final @ColorInt int scHigh;

        if (!notificationFooterBackgroundTintOptimization()) {
            if (notificationShadeBlur()) {
                if (mIsBlurSupported) {
                    Color backgroundColor = Color.valueOf(
                            SurfaceEffectColors.surfaceEffect1(getContext()));
                    scHigh = ColorUtils.setAlphaComponent(backgroundColor.toArgb(), 0xFF);
                    // Apply alpha on background drawables. Keep subtle glass tint when Kaca
                    // glass surfaces are active so History / Clear all / Settings show crisp glass.
                    int backgroundAlpha = (int) (backgroundColor.alpha() * 0xFF);
                    if (com.android.systemui.yasvara.theme.YasKacaState.isGlassSurface) {
                        backgroundAlpha = Math.min(backgroundAlpha, 24);
                    }
                    clearAllBg.setAlpha(backgroundAlpha);
                    settingsBg.setAlpha(backgroundAlpha);
                    if (historyBg != null) {
                        historyBg.setAlpha(backgroundAlpha);
                    }
                } else {
                    scHigh = mContext.getColor(
                            com.android.internal.R.color.materialColorSurfaceContainer);
                }
            } else {
                scHigh = mContext.getColor(
                        com.android.internal.R.color.materialColorSurfaceContainerHigh);
            }
            if (scHigh != 0) {
                final ColorFilter bgColorFilter = new PorterDuffColorFilter(scHigh, SRC_ATOP);
                clearAllBg.setColorFilter(bgColorFilter);
                settingsBg.setColorFilter(bgColorFilter);
                historyBg.setColorFilter(bgColorFilter);
            }
        } else {
            scHigh = 0;
        }

        if (com.android.systemui.yasvara.theme.YasKacaState.isGlassSurface) {
            if (clearAllBg != null) clearAllBg.mutate().setAlpha(24);
            if (settingsBg != null) settingsBg.mutate().setAlpha(24);
            if (historyBg != null) historyBg.mutate().setAlpha(24);
        }

        mClearAllButton.setBackground(clearAllBg);
        mClearAllButton.setTextColor(onSurface);

        mSettingsButton.setBackground(settingsBg);
        mSettingsButton.setCompoundDrawableTintList(ColorStateList.valueOf(onSurface));

        mHistoryButton.setBackground(historyBg);
        mHistoryButton.setCompoundDrawableTintList(ColorStateList.valueOf(onSurface));

        applyYasCustomClearAllFab();

        mSeenNotifsFooterTextView.setTextColor(onSurface);
        mSeenNotifsFooterTextView.setCompoundDrawableTintList(ColorStateList.valueOf(onSurface));

        ColorUpdateLogger colorUpdateLogger = ColorUpdateLogger.getInstance();
        if (colorUpdateLogger != null) {
            colorUpdateLogger.logEvent("Footer.updateColors()",
                    "textColor(onSurface)=" + hexColorString(onSurface)
                            + " backgroundTint(surfaceContainerHigh)=" + hexColorString(scHigh)
                            + " background=" + DrawableDumpKt.dumpToString(settingsBg));
        }
    }

    /**
     * Skins the Notification Shade Clear-All footer into:
     * - HyperOS 4: centered 51×51dp circular frosted-glass "✕" FAB (hides History/Settings pills).
     * - ColorOS 16: centered 88×44dp wide pill full AGSL Liquid Glass "✕" button.
     * - AOSP: 100% untouched stock layout (zero residual modifications).
     */
    private String mLastYasAppliedStyle = null;

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        if (isVisible) {
            final String curStyle = com.android.systemui.yasvara.theme.YasKacaState.qsConfig
                    .getStyle();
            if (!curStyle.equals(mLastYasAppliedStyle)) {
                updateColors();
                updateContent();
            }
        }
    }

    private void applyYasCustomClearAllFab() {
        if (mClearAllButton == null) return;
        mLastYasAppliedStyle = com.android.systemui.yasvara.theme.YasKacaState.qsConfig.getStyle();
        final float density = getResources().getDisplayMetrics().density;
        final ViewGroup.LayoutParams lp = mClearAllButton.getLayoutParams();
        if (!com.android.systemui.yasvara.theme.YasKacaState.qsConfig.isCustomSkinActive()) {
            if (mContent != null) {
                mContent.setPadding(
                        mContent.getPaddingLeft(),
                        Math.round(12f * density),
                        mContent.getPaddingRight(),
                        0);
            }
            if (lp != null && lp.width != 0) {
                lp.width = 0;
                lp.height = Math.round(48f * density);
                mClearAllButton.setLayoutParams(lp);
            }
            if (mStockClearAllCaptured) {
                mClearAllButton.setPadding(
                        mStockClearAllPaddingLeft,
                        mStockClearAllPaddingTop,
                        mStockClearAllPaddingRight,
                        mStockClearAllPaddingBottom);
                mClearAllButton.setMinWidth(mStockClearAllMinWidth);
                mClearAllButton.setMinHeight(mStockClearAllMinHeight);
                mClearAllButton.setGravity(mStockClearAllGravity);
            }
            mClearAllButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            mClearAllButton.setOnTouchListener(null);
            mClearAllButton.setScaleX(1f);
            mClearAllButton.setScaleY(1f);
            mClearAllButton.setRotation(0f);
            updateClearAllButtonText();
            if (mSettingsButton != null) {
                mSettingsButton.setVisibility(mSettingsButtonVisible ? View.VISIBLE : View.GONE);
            }
            if (mHistoryButton != null) {
                mHistoryButton.setVisibility(mHistoryButtonVisible ? View.VISIBLE : View.GONE);
            }
            return;
        }
        final boolean isColorOs = "coloros".equals(
                com.android.systemui.yasvara.theme.YasKacaState.qsConfig.getStyle());
        final boolean isIos27 = "ios27".equals(
                com.android.systemui.yasvara.theme.YasKacaState.qsConfig.getStyle());
        final boolean isDark = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        if (mHistoryButton != null) mHistoryButton.setVisibility(View.GONE);
        if (mSettingsButton != null) mSettingsButton.setVisibility(View.GONE);
        if (mContent != null) {
            // iOS 27 CoverSheet reserves bottom space for the Lock Screen Flashlight/Camera discs
            // so the Clear pill never collides with bottom quick actions.
            mContent.setPadding(
                    mContent.getPaddingLeft(),
                    Math.round((isIos27 ? 14f : (isColorOs ? 20f : 18f)) * density),
                    mContent.getPaddingRight(),
                    Math.round((isIos27 ? 104f : (isColorOs ? 16f : 14f)) * density));
        }

        final int targetW = Math.round((isIos27 ? 84f : (isColorOs ? 88f : 51f)) * density);
        final int targetH = Math.round((isIos27 ? 36f : (isColorOs ? 44f : 51f)) * density);
        if (lp != null && (lp.width != targetW || lp.height != targetH)) {
            lp.width = targetW;
            lp.height = targetH;
            mClearAllButton.setLayoutParams(lp);
        }
        mClearAllButton.setPadding(0, 0, 0, 0);
        mClearAllButton.setMinWidth(0);
        mClearAllButton.setMinHeight(0);
        mClearAllButton.setGravity(Gravity.CENTER);
        mClearAllButton.setText(isIos27 ? "Clear" : "\u2715");
        mClearAllButton.setTextSize(TypedValue.COMPLEX_UNIT_SP,
                isIos27 ? 14f : (isColorOs ? 18f : 19f));
        mClearAllButton.setTextColor(isIos27 ? 0xF5FFFFFF : (isDark ? 0xF0FFFFFF : 0xDE1A1C1E));

        if (isIos27) {
            final GradientDrawable pillBg = new GradientDrawable();
            pillBg.setShape(GradientDrawable.RECTANGLE);
            pillBg.setCornerRadius(targetH / 2f);
            pillBg.setColor(0x401E2026);
            pillBg.setStroke(Math.max(1, Math.round(1.0f * density)), 0x59FFFFFF);
            mClearAllButton.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(0x33FFFFFF), pillBg, null));
            mClearAllButton.setOnTouchListener((v, event) -> {
                final int act = event.getActionMasked();
                if (act == android.view.MotionEvent.ACTION_DOWN) {
                    v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).start();
                } else if (act == android.view.MotionEvent.ACTION_UP
                        || act == android.view.MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(180).start();
                }
                return false;
            });
        } else if (isColorOs) {
            // ColorOS 16 renders full AGSL Liquid Glass directly in FooterViewButton#onDraw;
            // keep only a transparent pill ripple mask for touch feedback.
            final GradientDrawable rippleMask = new GradientDrawable();
            rippleMask.setShape(GradientDrawable.RECTANGLE);
            rippleMask.setCornerRadius(targetH / 2f);
            rippleMask.setColor(Color.WHITE);
            mClearAllButton.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(isDark ? 0x33FFFFFF : 0x26000000), null, rippleMask));
            mClearAllButton.setOnTouchListener((v, event) -> {
                final int act = event.getActionMasked();
                if (act == android.view.MotionEvent.ACTION_DOWN) {
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(110).start();
                } else if (act == android.view.MotionEvent.ACTION_UP
                        || act == android.view.MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(200).start();
                }
                return false;
            });
        } else {
            final GradientDrawable fabBg = new GradientDrawable();
            fabBg.setShape(GradientDrawable.RECTANGLE);
            fabBg.setCornerRadius(targetH / 2f);
            fabBg.setColor(com.android.systemui.yasvara.theme.YasKacaState.isGlassSurface
                    ? (isDark ? 0x38FFFFFF : 0x52FFFFFF)
                    : (isDark ? 0x521C2028 : 0xD8F2F4F8));
            fabBg.setStroke(
                    Math.max(1, Math.round(1.0f * density)),
                    isDark ? 0x66FFFFFF : 0x80FFFFFF);
            mClearAllButton.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(isDark ? 0x33FFFFFF : 0x26000000), fabBg, null));
            mClearAllButton.setOnTouchListener((v, event) -> {
                final int act = event.getActionMasked();
                if (act == android.view.MotionEvent.ACTION_DOWN) {
                    v.animate().scaleX(0.86f).scaleY(0.86f).setDuration(110).start();
                } else if (act == android.view.MotionEvent.ACTION_UP
                        || act == android.view.MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(220).start();
                    if (act == android.view.MotionEvent.ACTION_UP) {
                        // HyperOS 4 CircleAndTickAnimView X-rotate 0 -> -90deg click feedback
                        v.animate().rotation(-90f).setDuration(200)
                                .withEndAction(() -> v.setRotation(0f)).start();
                    }
                }
                return false;
            });
        }
    }

    public void setIsBlurSupported(boolean isBlurSupported) {
        if (notificationShadeBlur()) {
            if (mIsBlurSupported == isBlurSupported) {
                return;
            }
            mIsBlurSupported = isBlurSupported;
            updateColors();
        }
    }

    @Override
    @NonNull
    public ExpandableViewState createExpandableViewState() {
        return new FooterViewState();
    }

    public class FooterViewState extends ExpandableViewState {
        /**
         * used to hide the content of the footer to animate.
         * #hide is applied without animation, but #hideContent has animation.
         */
        public boolean hideContent;

        /**
         * When true, skip animating Y on the next #animateTo.
         * Once true, remains true until reset in #animateTo.
         */
        public boolean resetY = false;

        @Override
        public void copyFrom(ViewState viewState) {
            super.copyFrom(viewState);
            if (viewState instanceof FooterViewState) {
                hideContent = ((FooterViewState) viewState).hideContent;
            }
        }

        @Override
        public void applyToView(View view) {
            super.applyToView(view);
            if (view instanceof FooterView) {
                FooterView footerView = (FooterView) view;
                footerView.setContentVisibleAnimated(!hideContent);
            }
        }

        @Override
        public void animateTo(View child, AnimationProperties properties) {
            if (child instanceof FooterView) {
                // Must set animateY=false before super.animateTo, which checks for animateY
                if (resetY) {
                    properties.getAnimationFilter().animateY = false;
                    resetY = false;
                }
            }
            super.animateTo(child, properties);
        }
    }
}
