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

package com.android.systemui.globalactions;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.text.Layout;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewRootImpl;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.internal.R;
import com.android.internal.graphics.drawable.BackgroundBlurDrawable;
import com.android.systemui.yasvara.theme.YasKacaState;

/**
 * Layout for GlobalActions items.
 */
public class GlobalActionsItem extends LinearLayout {
    private BackgroundBlurDrawable mGlassBlurDrawable;

    public GlobalActionsItem(Context context) {
        super(context);
    }

    public GlobalActionsItem(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public GlobalActionsItem(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!YasKacaState.isGlassSurface || YasKacaState.blurDisabled) {
            return;
        }
        final View icon = findViewById(R.id.icon);
        final ViewRootImpl viewRoot = getViewRootImpl();
        if (icon == null || viewRoot == null) {
            return;
        }
        final Drawable existingBg = icon.getBackground();
        if (existingBg == null || existingBg instanceof LayerDrawable) {
            return;
        }
        final int blurRadius = getResources().getDimensionPixelSize(
                com.android.systemui.res.R.dimen.global_actions_blur_radius);
        final float cornerRadius = getResources().getDimensionPixelSize(
                com.android.systemui.res.R.dimen.global_actions_button_size) * 0.5f;

        final BackgroundBlurDrawable blurDrawable = viewRoot.createBackgroundBlurDrawable();
        blurDrawable.setBlurRadius(blurRadius);
        blurDrawable.setCornerRadius(cornerRadius);
        blurDrawable.setVisible(true, false);
        mGlassBlurDrawable = blurDrawable;

        final Drawable translucentTint = existingBg.mutate();
        translucentTint.setAlpha(42);
        icon.setBackground(new LayerDrawable(new Drawable[] {blurDrawable, translucentTint}));
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mGlassBlurDrawable != null) {
            mGlassBlurDrawable.setVisible(false, false);
            mGlassBlurDrawable.setBlurRadius(0);
            mGlassBlurDrawable = null;
        }
        super.onDetachedFromWindow();
    }

    private TextView getTextView() {
        return (TextView) findViewById(R.id.message);
    }

    /**
     * Sets this item to marquee or not.
     */
    public void setMarquee(boolean marquee) {
        TextView text = getTextView();
        text.setSingleLine(marquee);
        text.setEllipsize(marquee ? TextUtils.TruncateAt.MARQUEE : TextUtils.TruncateAt.END);
    }

    /**
     * Determines whether the message for this item has been truncated.
     */
    public boolean isTruncated() {
        TextView message = getTextView();
        if (message != null) {
            Layout messageLayout = message.getLayout();
            if (messageLayout != null) {
                if (messageLayout.getLineCount() > 0) {
                    // count the number of ellipses in the last line.
                    int ellipses = messageLayout.getEllipsisCount(
                            messageLayout.getLineCount() - 1);
                    // If ellipses are present, the line was forced to truncate.
                    return ellipses > 0;
                }
            }
        }
        return false;
    }
}
