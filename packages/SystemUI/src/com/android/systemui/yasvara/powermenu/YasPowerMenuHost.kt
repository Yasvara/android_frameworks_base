/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.powermenu

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.android.compose.theme.PlatformTheme
import com.android.systemui.compose.ComposeInitializer
import com.android.systemui.yasvara.skin.YasPowerMenuRenderer
import com.android.systemui.yasvara.skins.coloros.ColorOsPowerMenuRenderer
import com.android.systemui.yasvara.skins.ios27.core.Ios27LiveBackdropCapture
import com.android.systemui.yasvara.skins.ios27.powermenu.Ios27PowerMenuRenderer
import com.android.systemui.yasvara.theme.YasPowerMenuStyles

/**
 * Pluggable Power Menu host router for `GlobalActionsDialogLite`.
 *
 * - `aosp` (default): `isCustomStyle == false` -> stock AOSP `global_actions_grid_lite` runs
 *   untouched with ZERO Compose inflation and ZERO overhead.
 * - `hyperos4`: mounts [HyperOs4PowerMenuRenderer].
 * - `coloros`: mounts [ColorOsPowerMenuRenderer].
 */
object YasPowerMenuHost {

    @JvmStatic
    fun isCustomStyle(style: String?): Boolean =
        style == YasPowerMenuStyles.HYPEROS4 ||
            style == YasPowerMenuStyles.COLOROS ||
            style == YasPowerMenuStyles.IOS27

    @JvmStatic
    fun createRootView(
        context: Context,
        style: String,
        callbacks: YasPowerMenuCallbacks,
    ): View {
        val renderer: YasPowerMenuRenderer =
            when (style) {
                YasPowerMenuStyles.COLOROS -> ColorOsPowerMenuRenderer()
                YasPowerMenuStyles.IOS27 -> {
                    Ios27LiveBackdropCapture.captureAsync(force = true)
                    Ios27PowerMenuRenderer()
                }
                else -> HyperOs4PowerMenuRenderer()
            }
        val root = YasPowerMenuRootLayout(context)
        val composeView =
            ComposeView(context).apply {
                setViewCompositionStrategy(
                    ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool
                )
                setContent {
                    PlatformTheme(isDarkTheme = true) {
                        renderer.Render(callbacks = callbacks, modifier = Modifier)
                    }
                }
            }
        root.addView(
            composeView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        return root
    }

    /**
     * Top-level dialog content child (`parent.id == android.R.id.content`) that binds
     * [ComposeInitializer] for `ViewTreeLifecycleOwner` & `SavedStateRegistryOwner` inside
     * `SystemUIDialog` (which subclasses `AlertDialog`, not `ComponentDialog`).
     */
    private class YasPowerMenuRootLayout(context: Context) : FrameLayout(context) {
        init {
            layoutParams =
                LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            clipChildren = false
            clipToPadding = false
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            ComposeInitializer.onAttachedToWindow(this)
        }

        override fun onDetachedFromWindow() {
            ComposeInitializer.onDetachedFromWindow(this)
            super.onDetachedFromWindow()
        }
    }
}
