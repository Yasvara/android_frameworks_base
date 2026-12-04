/*
 * Copyright (C) 2017 The Android Open Source Project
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

package com.android.keyguard;

import android.animation.LayoutTransition;
import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.annotation.ColorInt;
import android.annotation.StyleRes;
import android.app.PendingIntent;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.text.LineBreaker;
import android.net.Uri;
import android.os.Trace;
import android.text.TextUtils;
import android.text.TextUtils.TruncateAt;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.view.animation.Animation;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.slice.SliceItem;
import androidx.slice.core.SliceQuery;
import androidx.slice.widget.RowContent;
import androidx.slice.widget.SliceContent;

import com.android.app.animation.Interpolators;
import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.graphics.ColorUtils;
import com.android.settingslib.Utils;
import com.android.systemui.keyguard.KeyguardSliceProvider;
import com.android.systemui.res.R;
import com.android.systemui.util.wakelock.KeepAwakeAnimationListener;

import java.io.PrintWriter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * View visible under the clock on the lock screen and AoD.
 */
public class KeyguardSliceView extends LinearLayout {

    private static final String TAG = "KeyguardSliceView";
    public static final int DEFAULT_ANIM_DURATION = 550;

    private final LayoutTransition mLayoutTransition;
    @VisibleForTesting
    TextView mTitle;
    private Row mRow;
    private int mTextColor;
    private float mDarkAmount = 0;

    private int mIconSize;
    private int mIconSizeWithHeader;
    /**
     * Runnable called whenever the view contents change.
     */
    private static final Uri DATE_URI = Uri.parse(KeyguardSliceProvider.KEYGUARD_DATE_URI);

    private Runnable mContentChangeListener;
    private boolean mHasHeader;
    private View.OnClickListener mOnClickListener;
    private String mYasDateStyle = "stock";
    private String mYasAodDateStyle = "same";
    private boolean mYasShowAlarm = true;
    private int mYasDateColor = 0;
    private int mYasAodColor = 0;
    private String mLastAppliedEffectiveStyle = null;
    private long mLastAppliedMinute = -1L;
    private View mLastStyledRowTarget = null;
    private CharSequence mRawTitle;
    private float mDefaultTitleTextSizePx = -1f;
    private android.graphics.Typeface mDefaultTitleTypeface;

    public KeyguardSliceView(Context context, AttributeSet attrs) {
        super(context, attrs);

        Resources resources = context.getResources();
        mLayoutTransition = new LayoutTransition();
        mLayoutTransition.setStagger(LayoutTransition.CHANGE_APPEARING, DEFAULT_ANIM_DURATION / 2);
        mLayoutTransition.setDuration(LayoutTransition.APPEARING, DEFAULT_ANIM_DURATION);
        mLayoutTransition.setDuration(LayoutTransition.DISAPPEARING, DEFAULT_ANIM_DURATION / 2);
        mLayoutTransition.disableTransitionType(LayoutTransition.CHANGE_APPEARING);
        mLayoutTransition.disableTransitionType(LayoutTransition.CHANGE_DISAPPEARING);
        mLayoutTransition.setInterpolator(LayoutTransition.APPEARING,
                Interpolators.FAST_OUT_SLOW_IN);
        mLayoutTransition.setInterpolator(LayoutTransition.DISAPPEARING, Interpolators.ALPHA_OUT);
        mLayoutTransition.setAnimateParentHierarchy(false);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        mTitle = findViewById(R.id.title);
        mRow = findViewById(R.id.row);
        mTextColor = Utils.getColorAttrDefaultColor(mContext, R.attr.wallpaperTextColor);
        mIconSize = (int) mContext.getResources().getDimension(R.dimen.widget_icon_size);
        mIconSizeWithHeader = (int) mContext.getResources().getDimension(R.dimen.header_icon_size);
        mTitle.setBreakStrategy(LineBreaker.BREAK_STRATEGY_BALANCED);
        mDefaultTitleTextSizePx = mTitle.getTextSize();
        mDefaultTitleTypeface = mTitle.getTypeface();
        setClipChildren(false);
        setClipToPadding(false);
        if (mRow != null) {
            mRow.setClipChildren(false);
            mRow.setClipToPadding(false);
        }
    }

    /**
     * Multi-style Lock Screen calendar/date renderer (`stock`, `full`, `pill`,
     * `stacked`, `slash`, `mono`, `hidden`), shared 1:1 between real Lock Screen and Studio preview.
     */
    public void setYasDateStyle(String style) {
        final String next = (style == null || style.isEmpty()) ? "stock" : style;
        final boolean changed = !next.equals(mYasDateStyle);
        if (!changed && mLastAppliedEffectiveStyle != null) return;
        mYasDateStyle = next;
        applyYasDateStyle(changed);
    }

    /**
     * Optional AOD calendar/date style (`same`, `stock`, `full`, `pill`, `stacked`, `slash`,
     * `mono`, `hidden`) that smoothly cross-morphs with [mYasDateStyle] across darkAmount 0..1.
     */
    public void setYasAodDateStyle(String aodStyle) {
        final String next = (aodStyle == null || aodStyle.isEmpty()) ? "same" : aodStyle;
        final boolean changed = !next.equals(mYasAodDateStyle);
        if (!changed && mLastAppliedEffectiveStyle != null) return;
        mYasAodDateStyle = next;
        applyYasDateStyle(changed);
    }

    /** Controls whether next-alarm slice chips beside the date are visible. */
    public void setYasShowAlarm(boolean show) {
        if (mYasShowAlarm == show && mRow != null) {
            applyAlarmVisibility();
            return;
        }
        mYasShowAlarm = show;
        applyAlarmVisibility();
    }

    private void applyAlarmVisibility() {
        if (mRow == null) return;
        for (int i = 0; i < mRow.getChildCount(); i++) {
            View child = mRow.getChildAt(i);
            Object tag = child.getTag();
            if (tag != null && tag.toString().toLowerCase(java.util.Locale.ROOT).contains("alarm")) {
                int desired = mYasShowAlarm ? VISIBLE : GONE;
                if (child.getVisibility() != desired) {
                    child.setVisibility(desired);
                }
            }
        }
    }

    /**
     * Computes the tight local bounding box of ALL visible date + alarm content inside this
     * KeyguardSliceView (measuring exact text line widths + compound icon padding), so selection
     * frames and rotation/scale pivots align pixel-exact with both Date and Alarm together!
     */
    public android.graphics.RectF computeVisibleContentBoundsLocal() {
        android.graphics.RectF union = new android.graphics.RectF();
        if (mTitle != null && mHasHeader && mTitle.getVisibility() == VISIBLE
                && mTitle.getWidth() > 0 && mTitle.getHeight() > 0) {
            unionChildTextRect(mTitle, union);
        }
        if (mRow != null && mRow.getVisibility() == VISIBLE) {
            for (int i = 0; i < mRow.getChildCount(); i++) {
                View child = mRow.getChildAt(i);
                if (child.getVisibility() != VISIBLE || child.getWidth() <= 0 || child.getHeight() <= 0) {
                    continue;
                }
                if (child instanceof TextView) {
                    unionChildTextRect((TextView) child, union);
                } else {
                    android.graphics.Rect r = new android.graphics.Rect(0, 0, child.getWidth(), child.getHeight());
                    try {
                        offsetDescendantRectToMyCoords(child, r);
                        union.union(r.left, r.top, r.right, r.bottom);
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        }
        return union;
    }

    private void unionChildTextRect(TextView tv, android.graphics.RectF outUnion) {
        android.text.Layout layout = tv.getLayout();
        float textW = 0f;
        if (layout != null && layout.getLineCount() > 0) {
            for (int i = 0; i < layout.getLineCount(); i++) {
                float lw = layout.getLineWidth(i);
                if (lw > textW) textW = lw;
            }
        } else {
            CharSequence cs = tv.getText();
            if (cs != null && cs.length() > 0) {
                textW = tv.getPaint().measureText(cs.toString());
            }
        }
        float contentW = Math.max(1f, Math.min(
                (float) tv.getWidth(),
                textW + tv.getCompoundPaddingLeft() + tv.getCompoundPaddingRight()));
        int horizGravity = Gravity.getAbsoluteGravity(tv.getGravity(), tv.getLayoutDirection())
                & Gravity.HORIZONTAL_GRAVITY_MASK;
        float left;
        if (horizGravity == Gravity.CENTER_HORIZONTAL) {
            left = Math.max(0f, (tv.getWidth() - contentW) * 0.5f);
        } else if (horizGravity == Gravity.RIGHT) {
            left = Math.max(0f, tv.getWidth() - contentW);
        } else {
            left = 0f;
        }
        android.graphics.Rect r = new android.graphics.Rect(
                Math.round(left), 0, Math.round(left + contentW), tv.getHeight());
        try {
            offsetDescendantRectToMyCoords(tv, r);
            outUnion.union(r.left, r.top, r.right, r.bottom);
        } catch (IllegalArgumentException ignored) {
        }
    }

    /**
     * Returns the actual visible date TextView (`mTitle` when header is visible, otherwise the
     * `KEYGUARD_DATE_URI` child inside `mRow`), or null if none is currently visible.
     */
    public View findVisibleDateView() {
        if (mTitle != null && mHasHeader && mTitle.getVisibility() == VISIBLE) {
            return mTitle;
        }
        KeyguardSliceTextView rowDate = resolveDateRowView();
        if (rowDate != null && rowDate.getVisibility() == VISIBLE) {
            return rowDate;
        }
        return null;
    }

    private KeyguardSliceTextView resolveDateRowView() {
        if (mRow == null) return null;
        View tagged = mRow.findViewWithTag(DATE_URI);
        if (tagged instanceof KeyguardSliceTextView) {
            return (KeyguardSliceTextView) tagged;
        }
        if (!mHasHeader && mRow.getChildCount() > 0) {
            View first = mRow.getChildAt(0);
            if (first instanceof KeyguardSliceTextView) {
                Object tag = first.getTag();
                if (tag == null || DATE_URI.equals(tag)) {
                    return (KeyguardSliceTextView) first;
                }
            }
        }
        return null;
    }

    private void applyYasDateStyle() {
        applyYasDateStyle(false);
    }

    private void applyYasDateStyle(boolean force) {
        final String baseStyle =
                (mYasDateStyle == null || mYasDateStyle.isEmpty()) ? "stock" : mYasDateStyle;
        final String aodStyle =
                (mYasAodDateStyle == null || mYasAodDateStyle.isEmpty()
                        || "same".equals(mYasAodDateStyle))
                        ? baseStyle
                        : mYasAodDateStyle;
        final boolean morphs = !aodStyle.equals(baseStyle);
        final String effectiveStyle = (morphs && mDarkAmount >= 0.5f) ? aodStyle : baseStyle;

        final float morphAlpha;
        final float morphScale;
        if (!morphs) {
            morphAlpha = "hidden".equals(effectiveStyle) ? 0f : 1f;
            morphScale = 1f;
        } else {
            final float clamped = Math.max(0f, Math.min(1f, mDarkAmount));
            morphScale = 1f - 0.07f * (float) Math.sin(Math.PI * clamped);
            if (clamped <= 0.25f) {
                morphAlpha = "hidden".equals(baseStyle) ? 0f : 1f;
            } else if (clamped < 0.5f) {
                final float u = (clamped - 0.25f) / 0.25f;
                final float smooth = u * u * (3f - 2f * u);
                morphAlpha = "hidden".equals(baseStyle) ? 0f : Math.max(0f, 1f - smooth);
            } else if (clamped < 0.75f) {
                final float u = (clamped - 0.5f) / 0.25f;
                final float smooth = u * u * (3f - 2f * u);
                morphAlpha = "hidden".equals(aodStyle) ? 0f : Math.min(1f, smooth);
            } else {
                morphAlpha = "hidden".equals(aodStyle) ? 0f : 1f;
            }
        }

        final KeyguardSliceTextView rowDate = resolveDateRowView();
        final long currentMinute = System.currentTimeMillis() / 60000L;
        final boolean needsFullRestyle = force
                || !effectiveStyle.equals(mLastAppliedEffectiveStyle)
                || currentMinute != mLastAppliedMinute
                || rowDate != mLastStyledRowTarget;

        if (!needsFullRestyle) {
            // Fast 120 Hz path during doze transitions: update morph alpha, scale breath & card fill.
            updateDateMorphVisuals(mHasHeader ? mTitle : null, effectiveStyle, morphAlpha, morphScale);
            updateDateMorphVisuals(rowDate, effectiveStyle, morphAlpha, morphScale);
            return;
        }

        mLastAppliedEffectiveStyle = effectiveStyle;
        mLastAppliedMinute = currentMinute;
        mLastStyledRowTarget = rowDate;

        final float d = getResources().getDisplayMetrics().density;
        final java.util.Date now = new java.util.Date();
        final java.util.Locale loc = java.util.Locale.getDefault();

        if (mTitle != null && mHasHeader) {
            applyStyleToDateTarget(
                    mTitle,
                    mRawTitle,
                    mDefaultTitleTextSizePx,
                    mDefaultTitleTypeface,
                    effectiveStyle,
                    morphAlpha,
                    morphScale,
                    d,
                    now,
                    loc,
                    false);
        }
        if (rowDate != null) {
            applyStyleToDateTarget(
                    rowDate,
                    rowDate.getRawSliceText(),
                    rowDate.getDefaultTextSizePx(),
                    rowDate.getDefaultTypeface(),
                    effectiveStyle,
                    morphAlpha,
                    morphScale,
                    d,
                    now,
                    loc,
                    true);
        }
    }

    private void updateDateMorphVisuals(
            TextView target, String style, float morphAlpha, float morphScale) {
        if (target == null) return;
        if ("hidden".equals(style)) {
            if (target.getVisibility() != INVISIBLE) target.setVisibility(INVISIBLE);
            if (target.getAlpha() != 0f) target.setAlpha(0f);
            if (target.getScaleX() != 1f) target.setScaleX(1f);
            if (target.getScaleY() != 1f) target.setScaleY(1f);
            return;
        }
        if (target.getVisibility() != VISIBLE) {
            target.setVisibility(VISIBLE);
        }
        if (Math.abs(target.getAlpha() - morphAlpha) > 0.001f) target.setAlpha(morphAlpha);
        if (Math.abs(target.getScaleX() - morphScale) > 0.0005f) target.setScaleX(morphScale);
        if (Math.abs(target.getScaleY() - morphScale) > 0.0005f) target.setScaleY(morphScale);
        Drawable bg = target.getBackground();
        if (bg instanceof android.graphics.drawable.GradientDrawable) {
            android.graphics.drawable.GradientDrawable gd =
                    (android.graphics.drawable.GradientDrawable) bg;
            if ("pill".equals(style)) {
                int fillA = (int) (46f * (1f - 0.65f * mDarkAmount));
                gd.setColor(Color.argb(fillA, 255, 255, 255));
            } else if ("stacked".equals(style)) {
                int fillA = (int) (60f * (1f - 0.65f * mDarkAmount));
                gd.setColor(Color.argb(fillA, 15, 20, 30));
            }
        }
    }

    private void applyStyleToDateTarget(
            TextView target,
            CharSequence rawText,
            float defaultSizePx,
            android.graphics.Typeface defaultTypeface,
            String style,
            float morphAlpha,
            float morphScale,
            float d,
            java.util.Date now,
            java.util.Locale loc,
            boolean isRowChild) {
        final KeyguardSliceTextView sliceTextView =
                (target instanceof KeyguardSliceTextView) ? (KeyguardSliceTextView) target : null;

        if ("hidden".equals(style)) {
            target.setVisibility(INVISIBLE);
            target.setAlpha(0f);
            target.setScaleX(1f);
            target.setScaleY(1f);
            return;
        }

        target.setVisibility(VISIBLE);
        target.setAlpha(morphAlpha);
        target.setScaleX(morphScale);
        target.setScaleY(morphScale);

        // Reset defaults before applying the chosen style.
        if (sliceTextView != null) {
            sliceTextView.setUseYasCustomPadding(false);
        }
        target.setLetterSpacing(0f);
        target.setFontFeatureSettings(null);
        target.setSingleLine(false);
        target.setMaxLines(2);
        target.setLineSpacing(0f, 1f);
        target.setGravity(Gravity.CENTER);
        if (defaultSizePx > 0f) {
            target.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, defaultSizePx);
        }
        if (defaultTypeface != null) {
            target.setTypeface(defaultTypeface);
        }
        target.setBackground(null);
        if (!isRowChild) {
            target.setPadding(0, 0, 0, 0);
        }

        switch (style) {
            case "full": {
                // Editorial: full weekday + month ("Wednesday, Dec 2"), subtle tracking
                String fmt = new java.text.SimpleDateFormat("EEEE, MMM d", loc).format(now);
                target.setText(fmt);
                target.setLetterSpacing(0.02f);
                break;
            }
            case "pill": {
                // Glass Pill: uppercase "WED · DEC 2" inside a translucent rounded pill
                if (sliceTextView != null) {
                    sliceTextView.setUseYasCustomPadding(true);
                }
                String fmt = new java.text.SimpleDateFormat("EEE · MMM d", loc)
                        .format(now).toUpperCase(loc);
                target.setSingleLine(true);
                target.setMaxLines(1);
                target.setText(fmt);
                target.setLetterSpacing(0.08f);
                target.setGravity(Gravity.CENTER);
                if (defaultSizePx > 0f) {
                    target.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                            defaultSizePx * 0.78f);
                }
                target.setTypeface(android.graphics.Typeface.create(
                        "sans-serif-medium", android.graphics.Typeface.NORMAL));
                android.graphics.drawable.GradientDrawable bg =
                        new android.graphics.drawable.GradientDrawable();
                int fillA = (int) (46f * (1f - 0.65f * mDarkAmount));
                bg.setColor(Color.argb(fillA, 255, 255, 255));
                bg.setStroke((int) Math.max(1f, d), Color.argb(104, 255, 255, 255));
                bg.setCornerRadius(999f * d);
                target.setBackground(bg);
                int px = Math.round(12f * d);
                int py = Math.round(5f * d);
                target.setPadding(px, py, px, py);
                break;
            }
            case "stacked": {
                // Cal Card: compact calendar badge ("DEC\n02") with translucent card + border
                if (sliceTextView != null) {
                    sliceTextView.setUseYasCustomPadding(true);
                }
                String monthLabel = new java.text.SimpleDateFormat("MMM", loc)
                        .format(now).toUpperCase(loc);
                String dayNum = new java.text.SimpleDateFormat("dd", loc).format(now);
                android.text.SpannableStringBuilder sb =
                        new android.text.SpannableStringBuilder(monthLabel + "\n" + dayNum);
                sb.setSpan(new android.text.style.RelativeSizeSpan(0.68f), 0, monthLabel.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                        monthLabel.length() + 1, sb.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new android.text.style.RelativeSizeSpan(1.42f),
                        monthLabel.length() + 1, sb.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                target.setText(sb);
                target.setMaxLines(2);
                target.setGravity(Gravity.CENTER_HORIZONTAL);
                target.setLetterSpacing(0.06f);
                target.setLineSpacing(0f, 0.90f);
                android.graphics.drawable.GradientDrawable bg =
                        new android.graphics.drawable.GradientDrawable();
                int fillA = (int) (60f * (1f - 0.65f * mDarkAmount));
                bg.setColor(Color.argb(fillA, 15, 20, 30));
                bg.setStroke((int) Math.max(1f, d), Color.argb(96, 255, 255, 255));
                bg.setCornerRadius(14f * d);
                target.setBackground(bg);
                int px = Math.round(13f * d);
                int py = Math.round(7f * d);
                target.setPadding(px, py, px, py);
                break;
            }
            case "slash": {
                // Numeric: clean tabular "02 / 12 / 2026"
                String fmt = new java.text.SimpleDateFormat("dd / MM / yyyy", loc).format(now);
                target.setText(fmt);
                target.setFontFeatureSettings("tnum");
                target.setLetterSpacing(0.04f);
                target.setTypeface(android.graphics.Typeface.create(
                        "sans-serif-medium", android.graphics.Typeface.NORMAL));
                break;
            }
            case "mono": {
                // Tech Mono: "WED // 02 DEC" in monospace with subtle tracking
                String fmt = new java.text.SimpleDateFormat("EEE // dd MMM", loc)
                        .format(now).toUpperCase(loc);
                target.setText(fmt);
                target.setLetterSpacing(0.06f);
                if (defaultSizePx > 0f) {
                    target.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                            defaultSizePx * 0.84f);
                }
                target.setTypeface(android.graphics.Typeface.MONOSPACE);
                break;
            }
            default: {
                // Stock default formatted date (e.g. "Wed, Dec 2")
                if (rawText != null) {
                    target.setText(rawText);
                }
                break;
            }
        }
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        setLayoutTransition(isVisible ? mLayoutTransition : null);
    }

    /**
     * Returns whether the current visible slice has a title/header.
     */
    public boolean hasHeader() {
        return mHasHeader;
    }

    void hideSlice() {
        mTitle.setVisibility(GONE);
        mRow.setVisibility(GONE);
        mHasHeader = false;
        if (mContentChangeListener != null) {
            mContentChangeListener.run();
        }
    }

    Map<View, PendingIntent> showSlice(RowContent header, List<SliceContent> subItems) {
        Trace.beginSection("KeyguardSliceView#showSlice");
        mHasHeader = header != null;
        Map<View, PendingIntent> clickActions = new HashMap<>();

        if (!mHasHeader) {
            mTitle.setVisibility(GONE);
        } else {
            mTitle.setVisibility(VISIBLE);

            SliceItem mainTitle = header.getTitleItem();
            CharSequence title = mainTitle != null ? mainTitle.getText() : null;
            mRawTitle = title;
            mTitle.setText(title);
            if (header.getPrimaryAction() != null
                    && header.getPrimaryAction().getAction() != null) {
                clickActions.put(mTitle, header.getPrimaryAction().getAction());
            }
        }

        final int subItemsCount = subItems.size();
        final int blendedColor = getTextColor();
        final int startIndex = mHasHeader ? 1 : 0; // First item is header; skip it
        mRow.setVisibility(subItemsCount > 0 ? VISIBLE : GONE);
        LinearLayout.LayoutParams layoutParams = (LayoutParams) mRow.getLayoutParams();
        layoutParams.gravity = Gravity.START;
        mRow.setLayoutParams(layoutParams);

        for (int i = startIndex; i < subItemsCount; i++) {
            RowContent rc = (RowContent) subItems.get(i);
            SliceItem item = rc.getSliceItem();
            final Uri itemTag = item.getSlice().getUri();
            // Try to reuse the view if already exists in the layout
            KeyguardSliceTextView button = mRow.findViewWithTag(itemTag);
            if (button == null) {
                button = new KeyguardSliceTextView(mContext);
                button.setTextColor(blendedColor);
                button.setTag(itemTag);
                final int viewIndex = i - (mHasHeader ? 1 : 0);
                mRow.addView(button, viewIndex);
            }

            PendingIntent pendingIntent = null;
            if (rc.getPrimaryAction() != null) {
                pendingIntent = rc.getPrimaryAction().getAction();
            }
            clickActions.put(button, pendingIntent);

            final SliceItem titleItem = rc.getTitleItem();
            final CharSequence rawRowText = titleItem == null ? null : titleItem.getText();
            button.setRawSliceText(rawRowText);
            button.setText(rawRowText);
            button.setContentDescription(rc.getContentDescription());

            Drawable iconDrawable = null;
            SliceItem icon = SliceQuery.find(item.getSlice(),
                    android.app.slice.SliceItem.FORMAT_IMAGE);
            if (icon != null) {
                final int iconSize = mHasHeader ? mIconSizeWithHeader : mIconSize;
                iconDrawable = icon.getIcon().loadDrawable(mContext);
                if (iconDrawable != null) {
                    if (iconDrawable instanceof InsetDrawable) {
                        // System icons (DnD) use insets which are fine for centered slice content
                        // but will cause a slight indent for left/right-aligned slice views
                        iconDrawable = ((InsetDrawable) iconDrawable).getDrawable();
                    }
                    final int width = (int) (iconDrawable.getIntrinsicWidth()
                            / (float) iconDrawable.getIntrinsicHeight() * iconSize);
                    iconDrawable.setBounds(0, 0, Math.max(width, 1), iconSize);
                }
            }
            button.setCompoundDrawablesRelative(iconDrawable, null, null, null);
            button.setOnClickListener(mOnClickListener);
            button.setClickable(pendingIntent != null);
        }

        // Removing old views
        for (int i = 0; i < mRow.getChildCount(); i++) {
            View child = mRow.getChildAt(i);
            if (!clickActions.containsKey(child)) {
                mRow.removeView(child);
                i--;
            }
        }

        // Re-apply active calendar/date style & alarm visibility onto mTitle and mRow children.
        applyAlarmVisibility();
        applyYasDateStyle(true);

        if (mContentChangeListener != null) {
            mContentChangeListener.run();
        }
        Trace.endSection();

        return clickActions;
    }

    public void setDarkAmount(float darkAmount) {
        if (Math.abs(mDarkAmount - darkAmount) < 0.0005f) return;
        mDarkAmount = darkAmount;
        mRow.setDarkAmount(darkAmount);
        updateTextColors();
        applyYasDateStyle(false);
    }

    private void updateTextColors() {
        final int blendedColor = getTextColor();
        mTitle.setTextColor(blendedColor);
        int childCount = mRow.getChildCount();
        for (int i = 0; i < childCount; i++) {
            View v = mRow.getChildAt(i);
            if (v instanceof TextView) {
                ((TextView) v).setTextColor(blendedColor);
            }
        }
    }

    /**
     * Runnable that gets invoked every time the title or the row visibility changes.
     * @param contentChangeListener The listener.
     */
    public void setContentChangeListener(Runnable contentChangeListener) {
        mContentChangeListener = contentChangeListener;
    }

    /** Optional per-component awake color override (`0` = follow theme default). */
    public void setYasDateColor(@ColorInt int color) {
        if (mYasDateColor == color) return;
        mYasDateColor = color;
        updateTextColors();
    }

    /** Optional AOD accent color override (`0` = pure white). */
    public void setYasAodColor(@ColorInt int color) {
        if (mYasAodColor == color) return;
        mYasAodColor = color;
        updateTextColors();
    }

    @VisibleForTesting
    int getTextColor() {
        final int awake = (mYasDateColor != 0) ? mYasDateColor : mTextColor;
        final int aod = (mYasAodColor != 0) ? mYasAodColor : Color.WHITE;
        return ColorUtils.blendARGB(awake, aod, mDarkAmount);
    }

    @VisibleForTesting
    void setTextColor(@ColorInt int textColor) {
        mTextColor = textColor;
        updateTextColors();
    }

    void onDensityOrFontScaleChanged() {
        mIconSize = mContext.getResources().getDimensionPixelSize(R.dimen.widget_icon_size);
        mIconSizeWithHeader = (int) mContext.getResources().getDimension(R.dimen.header_icon_size);

        for (int i = 0; i < mRow.getChildCount(); i++) {
            View child = mRow.getChildAt(i);
            if (child instanceof KeyguardSliceTextView) {
                ((KeyguardSliceTextView) child).onDensityOrFontScaleChanged();
            }
        }
        applyYasDateStyle(true);
    }

    void onOverlayChanged() {
        for (int i = 0; i < mRow.getChildCount(); i++) {
            View child = mRow.getChildAt(i);
            if (child instanceof KeyguardSliceTextView) {
                ((KeyguardSliceTextView) child).onOverlayChanged();
            }
        }
        applyYasDateStyle(true);
    }
    public void dump(PrintWriter pw, String[] args) {
        pw.println("KeyguardSliceView:");
        pw.println("  mTitle: " + (mTitle == null ? "null" : mTitle.getVisibility() == VISIBLE));
        pw.println("  mRow: " + (mRow == null ? "null" : mRow.getVisibility() == VISIBLE));
        pw.println("  mTextColor: " + Integer.toHexString(mTextColor));
        pw.println("  mDarkAmount: " + mDarkAmount);
        pw.println("  mHasHeader: " + mHasHeader);
    }

    @Override
    public void setOnClickListener(View.OnClickListener onClickListener) {
        mOnClickListener = onClickListener;
        mTitle.setOnClickListener(onClickListener);
    }

    public static class Row extends LinearLayout {
        private Set<KeyguardSliceTextView> mKeyguardSliceTextViewSet = new HashSet();

        /**
         * This view is visible in AOD, which means that the device will sleep if we
         * don't hold a wake lock. We want to enter doze only after all views have reached
         * their desired positions.
         */
        private final Animation.AnimationListener mKeepAwakeListener;
        private LayoutTransition mLayoutTransition;
        private float mDarkAmount;

        public Row(Context context) {
            this(context, null);
        }

        public Row(Context context, AttributeSet attrs) {
            this(context, attrs, 0);
        }

        public Row(Context context, AttributeSet attrs, int defStyleAttr) {
            this(context, attrs, defStyleAttr, 0);
        }

        public Row(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
            super(context, attrs, defStyleAttr, defStyleRes);
            mKeepAwakeListener = new KeepAwakeAnimationListener(mContext);
        }

        @Override
        protected void onFinishInflate() {
            mLayoutTransition = new LayoutTransition();
            mLayoutTransition.setDuration(DEFAULT_ANIM_DURATION);

            PropertyValuesHolder left = PropertyValuesHolder.ofInt("left", 0, 1);
            PropertyValuesHolder right = PropertyValuesHolder.ofInt("right", 0, 1);
            ObjectAnimator changeAnimator = ObjectAnimator.ofPropertyValuesHolder((Object) null,
                    left, right);
            mLayoutTransition.setAnimator(LayoutTransition.CHANGE_APPEARING, changeAnimator);
            mLayoutTransition.setAnimator(LayoutTransition.CHANGE_DISAPPEARING, changeAnimator);
            mLayoutTransition.setInterpolator(LayoutTransition.CHANGE_APPEARING,
                    Interpolators.ACCELERATE_DECELERATE);
            mLayoutTransition.setInterpolator(LayoutTransition.CHANGE_DISAPPEARING,
                    Interpolators.ACCELERATE_DECELERATE);
            mLayoutTransition.setStartDelay(LayoutTransition.CHANGE_APPEARING,
                    DEFAULT_ANIM_DURATION);
            mLayoutTransition.setStartDelay(LayoutTransition.CHANGE_DISAPPEARING,
                    DEFAULT_ANIM_DURATION);

            ObjectAnimator appearAnimator = ObjectAnimator.ofFloat(null, "alpha", 0f, 1f);
            mLayoutTransition.setAnimator(LayoutTransition.APPEARING, appearAnimator);
            mLayoutTransition.setInterpolator(LayoutTransition.APPEARING, Interpolators.ALPHA_IN);

            ObjectAnimator disappearAnimator = ObjectAnimator.ofFloat(null, "alpha", 1f, 0f);
            mLayoutTransition.setInterpolator(LayoutTransition.DISAPPEARING,
                    Interpolators.ALPHA_OUT);
            mLayoutTransition.setDuration(LayoutTransition.DISAPPEARING, DEFAULT_ANIM_DURATION / 4);
            mLayoutTransition.setAnimator(LayoutTransition.DISAPPEARING, disappearAnimator);

            mLayoutTransition.setAnimateParentHierarchy(false);
        }

        @Override
        public void onVisibilityAggregated(boolean isVisible) {
            super.onVisibilityAggregated(isVisible);
            setLayoutTransition(isVisible ? mLayoutTransition : null);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int childCount = getChildCount();

            for (int i = 0; i < childCount; i++) {
                View child = getChildAt(i);
                if (child instanceof KeyguardSliceTextView) {
                    ((KeyguardSliceTextView) child).setMaxWidth(Integer.MAX_VALUE);
                }
            }

            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        /**
         * Set the amount (ratio) that the device has transitioned to doze.
         *
         * @param darkAmount Amount of transition to doze: 1f for doze and 0f for awake.
         */
        public void setDarkAmount(float darkAmount) {
            boolean isDozing = darkAmount != 0;
            boolean wasDozing = mDarkAmount != 0;
            if (isDozing == wasDozing) {
                return;
            }
            mDarkAmount = darkAmount;
            setLayoutAnimationListener(isDozing ? null : mKeepAwakeListener);
        }

        @Override
        public boolean hasOverlappingRendering() {
            return false;
        }

        @Override
        public void addView(View view, int index) {
            super.addView(view, index);

            if (view instanceof KeyguardSliceTextView) {
                mKeyguardSliceTextViewSet.add((KeyguardSliceTextView) view);
            }
        }

        @Override
        public void removeView(View view) {
            super.removeView(view);
            if (view instanceof KeyguardSliceTextView) {
                mKeyguardSliceTextViewSet.remove((KeyguardSliceTextView) view);
            }
        }
    }

    /**
     * Representation of an item that appears under the clock on main keyguard message.
     */
    @VisibleForTesting
    static class KeyguardSliceTextView extends TextView {

        @StyleRes
        private static int sStyleId = R.style.TextAppearance_Keyguard_Secondary;
        private boolean mUseYasCustomPadding = false;
        private float mDefaultTextSizePx = -1f;
        private android.graphics.Typeface mDefaultTypeface;
        private CharSequence mRawSliceText;

        KeyguardSliceTextView(Context context) {
            super(context, null /* attrs */, 0 /* styleAttr */, sStyleId);
            mDefaultTextSizePx = getTextSize();
            mDefaultTypeface = getTypeface();
            onDensityOrFontScaleChanged();
            setEllipsize(TruncateAt.END);
        }

        void setUseYasCustomPadding(boolean useCustomPadding) {
            mUseYasCustomPadding = useCustomPadding;
        }

        void setRawSliceText(CharSequence rawText) {
            mRawSliceText = rawText;
        }

        CharSequence getRawSliceText() {
            return mRawSliceText;
        }

        float getDefaultTextSizePx() {
            return mDefaultTextSizePx;
        }

        android.graphics.Typeface getDefaultTypeface() {
            return mDefaultTypeface;
        }

        public void onDensityOrFontScaleChanged() {
            if (!mUseYasCustomPadding) {
                updatePadding();
            }
        }

        public void onOverlayChanged() {
            setTextAppearance(sStyleId);
            mDefaultTextSizePx = getTextSize();
            mDefaultTypeface = getTypeface();
        }

        @Override
        public void setText(CharSequence text, BufferType type) {
            super.setText(text, type);
            updatePadding();
        }

        private void updatePadding() {
            if (mUseYasCustomPadding) {
                return;
            }
            boolean hasText = !TextUtils.isEmpty(getText());
            boolean isDate = Uri.parse(KeyguardSliceProvider.KEYGUARD_DATE_URI).equals(getTag());
            int padding = (int) getContext().getResources()
                    .getDimension(R.dimen.widget_horizontal_padding) / 2;
            int iconPadding = (int) mContext.getResources()
                    .getDimension(R.dimen.widget_icon_padding);
            // orientation is vertical, so add padding to top & bottom
            setPadding(!isDate ? iconPadding : 0, padding, 0, hasText ? padding : 0);

            setCompoundDrawablePadding(iconPadding);
        }

        @Override
        public void setTextColor(int color) {
            super.setTextColor(color);
            updateDrawableColors();
        }

        @Override
        public void setCompoundDrawablesRelative(Drawable start, Drawable top, Drawable end,
                Drawable bottom) {
            super.setCompoundDrawablesRelative(start, top, end, bottom);
            updateDrawableColors();
            updatePadding();
        }

        private void updateDrawableColors() {
            final int color = getCurrentTextColor();
            for (Drawable drawable : getCompoundDrawables()) {
                if (drawable != null) {
                    drawable.setTint(color);
                }
            }
        }
    }
}
