/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Button
import android.widget.CompoundButton
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.materialswitch.MaterialSwitch
import com.android.systemui.res.R
import com.android.systemui.statusbar.phone.SystemUIDialog
import com.android.systemui.yasvara.theme.YasKacaState
import com.android.systemui.yasvara.theme.YasQsStyles

/**
 * Applies 1:1 HyperOS 4 (`36dp` Kaca glass card + `#2672FF` accent) / ColorOS 16 (`36dp`
 * Aquamorphic glass card + `#1A8CFF` accent) skinning to AOSP `SystemUIDialog` QS Tile dialogs
 * (Wi-Fi/Internet, Bluetooth, Modes, Media Output, Cast, etc.) with ZERO overhead when `aosp`.
 *
 * Strips Material You Monet pink/coral tints from `Switch`, `ProgressBar`, `Button`, and connected
 * network rows so dialogs visually match the active OEM skin instead of stock Android Material 3.
 */
object YasDialogSkinHelper {

    @JvmStatic
    fun applyTileDialogSkin(dialog: SystemUIDialog) {
        val style = YasKacaState.qsConfig.style
        if (style != YasQsStyles.HYPEROS4 && style != YasQsStyles.COLOROS) {
            return
        }
        val window = dialog.window ?: return
        val title = window.attributes.title?.toString().orEmpty()
        if (title.contains("GlobalActions") || title.contains("VolumeDialog")) {
            return
        }

        val ctx: Context = dialog.context
        val density = ctx.resources.displayMetrics.density
        val isColorOs = style == YasQsStyles.COLOROS
        val accent = if (isColorOs) 0xFF1A8CFF.toInt() else 0xFF2672FF.toInt()
        val cornerPx = 36f * density
        val strokePx = (1.0f * density).toInt().coerceAtLeast(1)

        val decorView = window.decorView
        val animatedHost: View? =
            decorView.findViewByPredicate {
                it.getTag(com.android.systemui.animation.R.id.tag_dialog_background) != null
            }
        val attrs = window.attributes
        val isWindowFullscreen =
            attrs.width == WindowManager.LayoutParams.MATCH_PARENT &&
                attrs.height == WindowManager.LayoutParams.MATCH_PARENT
        val isFullscreenHosted = animatedHost != null || isWindowFullscreen

        // Centered floating 336dp × WRAP_CONTENT (max 470dp) glass sheet (`detail_panel = 36dp`).
        // Preserve fullscreen host sizing and launch windowAnimations once DialogTransitionAnimator
        // or maybeForceFullscreen() has wrapped the dialog window.
        val targetWidthPx = (336f * density).toInt()
        val displayW = ctx.resources.displayMetrics.widthPixels
        if (!isFullscreenHosted) {
            attrs.width = minOf(targetWidthPx, (displayW - 32f * density).toInt())
            attrs.height = WindowManager.LayoutParams.WRAP_CONTENT
            attrs.gravity = Gravity.CENTER
            window.setWindowAnimations(-1)
        }
        if (!YasKacaState.blurDisabled) {
            attrs.flags = attrs.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            attrs.blurBehindRadius = (56f * density).toInt()
            attrs.dimAmount = 0.34f
        } else {
            attrs.dimAmount = 0.45f
        }
        window.attributes = attrs

        val cardBg =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(
                    if (YasKacaState.isGlassSurface) {
                        if (isColorOs) 0xDC141822.toInt() else 0xDA161922.toInt()
                    } else {
                        if (isColorOs) 0xF2151922.toInt() else 0xF017191F.toInt()
                    }
                )
                setStroke(strokePx, 0x59FFFFFF)
            }

        val content = window.findViewById<View>(android.R.id.content) ?: decorView
        val cardTarget = (content as? ViewGroup)?.getChildAt(0) ?: content
        val roundOutlineProvider =
            object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                }
            }

        // Place the rounded GradientDrawable on the window DecorView before maybeForceFullscreen()
        // runs so DialogTransitionAnimator copies it to dialogContentWithBackground and extracts
        // its glass fill color + 36dp corner radius instead of falling back to opaque Color.BLACK
        // with 0dp corners during the chip-to-dialog morph.
        if (animatedHost != null) {
            if (animatedHost.background !is GradientDrawable) {
                animatedHost.background = cardBg
            }
            animatedHost.outlineProvider = roundOutlineProvider
            animatedHost.clipToOutline = true
        } else if (!isWindowFullscreen) {
            window.setBackgroundDrawable(cardBg)
            cardTarget.outlineProvider = roundOutlineProvider
            cardTarget.clipToOutline = true
        } else {
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            cardTarget.background = cardBg
            cardTarget.outlineProvider = roundOutlineProvider
            cardTarget.clipToOutline = true
        }

        // Suppress background CC tile blur regions while dialog is open (zero ghost glass circles!).
        YasKacaState.setSuppressShadeGlass(true)

        // Centered Folme/Aquamorphic scale+alpha pop-in for direct dialog.show() launches only.
        // Skip during onCreate() (before maybeForceFullscreen() / DialogTransitionAnimator setup)
        // and whenever DialogTransitionAnimator owns the morph animation.
        val animTagKey = R.id.internet_dialog_title
        if (dialog.isShowing && !isFullscreenHosted && cardTarget.getTag(animTagKey) == null) {
            cardTarget.setTag(animTagKey, true)
            decorView.scaleX = 0.88f
            decorView.scaleY = 0.88f
            decorView.alpha = 0f
            decorView.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(240L)
                .setInterpolator(android.view.animation.OvershootInterpolator(0.75f))
                .start()
        }

        skinViewTree(cardTarget, accent, density)

        val tagKey = R.id.internet_connectivity_dialog
        if (content.getTag(tagKey) == null) {
            val maxScrollPx = (280f * density).toInt()
            val listener =
                ViewTreeObserver.OnGlobalLayoutListener {
                    skinViewTree(cardTarget, accent, density)
                    val sv = cardTarget.findViewById<View>(R.id.scroll_view)
                    if (sv != null && sv.height > maxScrollPx && sv.layoutParams != null &&
                        sv.layoutParams.height != maxScrollPx
                    ) {
                        sv.layoutParams = sv.layoutParams.apply { height = maxScrollPx }
                    }
                }
            content.setTag(tagKey, listener)
            content.viewTreeObserver.addOnGlobalLayoutListener(listener)
            content.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        YasKacaState.setSuppressShadeGlass(true)
                    }

                    override fun onViewDetachedFromWindow(v: View) {
                        YasKacaState.setSuppressShadeGlass(false)
                        v.viewTreeObserver.removeOnGlobalLayoutListener(listener)
                        v.setTag(tagKey, null)
                        v.removeOnAttachStateChangeListener(this)
                    }
                }
            )
        }
    }

    private fun skinViewTree(root: View, accent: Int, density: Float) {
        when (root) {
            is SwitchCompat -> {
                val trackStates =
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(accent, 0x3DFFFFFF),
                    )
                val thumbStates =
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(Color.WHITE, 0xE6FFFFFF.toInt()),
                    )
                root.trackTintList = trackStates
                root.thumbTintList = thumbStates
                if (root is MaterialSwitch) {
                    root.trackDecorationTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                }
            }
            is Switch -> {
                val trackStates =
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(accent, 0x3DFFFFFF),
                    )
                val thumbStates =
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(Color.WHITE, 0xE6FFFFFF.toInt()),
                    )
                root.trackTintList = trackStates
                root.thumbTintList = thumbStates
            }
            is CompoundButton -> {
                val states =
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(accent, 0x80FFFFFF.toInt()),
                    )
                root.buttonTintList = states
            }
            is ProgressBar -> {
                val accentList = ColorStateList.valueOf(accent)
                root.indeterminateTintList = accentList
                root.progressTintList = accentList
                root.progressBackgroundTintList = ColorStateList.valueOf(0x28FFFFFF)
            }
            is Button -> {
                val pill =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 21f * density
                        setColor(0x2EFFFFFF)
                        setStroke(maxOf(1, (0.85f * density).toInt()), 0x4DFFFFFF)
                    }
                val hPad = (18f * density).toInt()
                val vPad = (8f * density).toInt()
                root.background = pill
                root.backgroundTintList = null
                root.setPadding(hPad, vPad, hPad, vPad)
                root.minHeight = (42f * density).toInt()
                root.setTextColor(0xF2FFFFFF.toInt())
            }
        }

        // Prevent NestedScrollView (`layout_height=match_parent`) from stretching dialog full-screen.
        if (root.id == R.id.scroll_view && root.layoutParams != null &&
            root.layoutParams.height == ViewGroup.LayoutParams.MATCH_PARENT
        ) {
            root.layoutParams =
                root.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
        }

        // Skin connected-network highlight rows (replace salmon/pink Monet switch_bar_bg_on!)
        when (root.id) {
            R.id.wifi_connected_layout,
            R.id.mobile_network_layout,
            R.id.ethernet_layout -> {
                if (root.background != null) {
                    val rowBg =
                        GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = 20f * density
                            setColor((accent and 0x00FFFFFF) or 0x38000000)
                            setStroke(maxOf(1, (1f * density).toInt()), (accent and 0x00FFFFFF) or 0x70000000)
                        }
                    root.background = rowBg
                    root.backgroundTintList = null
                }
            }
            R.id.divider -> {
                root.setBackgroundColor(0x26FFFFFF)
            }
            R.id.internet_dialog_title -> {
                (root as? TextView)?.setTextColor(Color.WHITE)
            }
            R.id.internet_dialog_subtitle -> {
                (root as? TextView)?.setTextColor(0xA6FFFFFF.toInt())
            }
        }

        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                skinViewTree(root.getChildAt(i), accent, density)
            }
        }
    }
}
