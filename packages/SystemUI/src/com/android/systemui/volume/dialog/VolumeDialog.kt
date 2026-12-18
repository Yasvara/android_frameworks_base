/*
 * Copyright (C) 2024 The Android Open Source Project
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

package com.android.systemui.volume.dialog

import android.content.Context
import android.database.ContentObserver
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.annotation.StyleRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.android.app.tracing.coroutines.coroutineScopeTraced
import com.android.compose.theme.PlatformTheme
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.VolumeDialogController
import com.android.systemui.res.R
import com.android.systemui.volume.Events
import com.android.systemui.volume.dialog.dagger.factory.VolumeDialogComponentFactory
import com.android.systemui.volume.dialog.domain.interactor.VolumeDialogVisibilityInteractor
import com.android.systemui.volume.dialog.shared.model.VolumeDialogVisibilityModel
import com.android.systemui.yasvara.skin.YasVolumeRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import javax.inject.Provider
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import android.provider.Settings
import com.android.internal.yasvara.YasvaraSettings

sealed interface VolumeDialogAnimation {

    data object Spring : VolumeDialogAnimation

    data class Window(@param:StyleRes @field:StyleRes val windowAnimationStyle: Int) :
        VolumeDialogAnimation

    data object Disabled : VolumeDialogAnimation
}

class VolumeDialog
@AssistedInject
constructor(
    @Application context: Context,
    private val componentFactory: VolumeDialogComponentFactory,
    private val visibilityInteractor: VolumeDialogVisibilityInteractor,
    private val volumeDialogController: VolumeDialogController,
    private val yasVolumeRenderers: Map<String, @JvmSuppressWildcards Provider<YasVolumeRenderer>>,
    @Assisted private val isVolumeDialogVertical: Boolean,
    @Assisted private val animation: VolumeDialogAnimation,
) : ComponentDialog(context, R.style.Theme_SystemUI_Dialog_Volume) {

    private val customRendererProvider: Provider<YasVolumeRenderer>? =
        yasVolumeRenderers[YasKacaState.volumeDialogConfig.style]
    private var volumePanelOnLeft: Boolean = false
    private var customOnLeftState by mutableStateOf(false)
    private var customVisibleState by mutableStateOf(true)
    // Null when expanded (full-screen dim backdrop catches outside tap); exact capsule Rect when
    // collapsed so touches outside the capsule pass cleanly through to the app underneath without
    // EVER calling WindowManager.relayoutWindow().
    private var customTouchableRect: Rect? = null
    private val customInternalInsetsListener =
        ViewTreeObserver.OnComputeInternalInsetsListener { inoutInfo ->
            val rect = customTouchableRect
            if (rect != null && !rect.isEmpty) {
                inoutInfo.setTouchableInsets(
                    ViewTreeObserver.InternalInsetsInfo.TOUCHABLE_INSETS_REGION
                )
                inoutInfo.touchableRegion.set(rect)
            } else {
                inoutInfo.setTouchableInsets(
                    ViewTreeObserver.InternalInsetsInfo.TOUCHABLE_INSETS_FRAME
                )
            }
        }

    private val volumePanelOnLeftObserver =
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                val onLeft =
                    Settings.Secure.getIntForUser(
                        context.contentResolver,
                        YasvaraSettings.Secure.VOLUME_PANEL_ON_LEFT,
                        0,
                        UserHandle.USER_CURRENT
                    ) != 0

                if (volumePanelOnLeft != onLeft) {
                    volumePanelOnLeft = onLeft
                    applyLayoutAndGravity()
                }
            }
        }

    private fun applyLayoutAndGravity() {
        val win = window ?: return
        val side = if (volumePanelOnLeft) Gravity.LEFT else Gravity.RIGHT
        customOnLeftState = volumePanelOnLeft
        if (customRendererProvider != null) {
            // Fixed MATCH_PARENT x MATCH_PARENT window (exact HyperOS 4 VolumePanelDialogController
            // architecture): ZERO relayoutWindow() calls during slide-in, expand, collapse, or exit!
            win.decorView.layoutDirection = View.LAYOUT_DIRECTION_LTR
            win.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            win.setGravity(Gravity.TOP)
            win.addFlags(
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            )
            return
        }
        val dialogView = win.decorView

        dialogView.layoutDirection =
            if (volumePanelOnLeft)
                View.LAYOUT_DIRECTION_RTL
            else
                View.LAYOUT_DIRECTION_LTR

        if (isVolumeDialogVertical) {
            win.setLayout(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            win.setGravity(side)
        } else {
            win.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            win.setGravity(Gravity.TOP or side)
        }
    }
    init {
        with(window!!) {
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            )
            addPrivateFlags(WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY)
            setType(WindowManager.LayoutParams.TYPE_VOLUME_OVERLAY)
            setWindowAnimations(
                (animation as? VolumeDialogAnimation.Window)?.windowAnimationStyle ?: -1
            )

            attributes =
                attributes.apply {
                    title = "VolumeDialog" // Not the same as Window#setTitle
                }
        }
        setCancelable(false)
        setCanceledOnTouchOutside(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val rendererProvider = customRendererProvider
        if (rendererProvider != null) {
            val renderer = rendererProvider.get()
            val composeView =
                ComposeView(context).apply {
                    setViewCompositionStrategy(
                        ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool
                    )
                    setContent {
                        PlatformTheme(isDarkTheme = true) {
                            renderer.Render(
                                controller = volumeDialogController,
                                visible = customVisibleState,
                                onLeft = customOnLeftState,
                                onUserInteraction = { visibilityInteractor.resetDismissTimeout() },
                                onOpenSettingsAndDismiss = {
                                    visibilityInteractor.dismissDialog(
                                        Events.DISMISS_REASON_SETTINGS_CLICKED
                                    )
                                },
                                onDismissRequest = {
                                    visibilityInteractor.dismissDialog(
                                        Events.DISMISS_REASON_TOUCH_OUTSIDE
                                    )
                                },
                                onTouchableBoundsChanged = { rect ->
                                    if (customTouchableRect != rect) {
                                        customTouchableRect = rect
                                        window?.decorView?.requestLayout()
                                    }
                                },
                                modifier = androidx.compose.ui.Modifier,
                            )
                        }
                    }
                }
            setContentView(composeView)
            composeView.repeatWhenAttached {
                visibilityInteractor.dialogVisibility.collectLatest { model ->
                    when (model) {
                        is VolumeDialogVisibilityModel.Visible -> {
                            customVisibleState = true
                        }
                        is VolumeDialogVisibilityModel.Dismissed -> {
                            customVisibleState = false
                            delay(220L)
                            if (isShowing) {
                                dismiss()
                            }
                        }
                        else -> Unit
                    }
                }
            }
            return
        }
        if (isVolumeDialogVertical) {
            setContentView(R.layout.volume_dialog)
        } else {
            setContentView(R.layout.volume_dialog_horizontal)
        }
        requireViewById<View>(R.id.volume_dialog).repeatWhenAttached {
            coroutineScopeTraced("[Volume]dialog") {
                val component = componentFactory.create(this)
                with(component.volumeDialogViewBinder()) {
                    bind(
                        dialog = this@VolumeDialog,
                        isVolumeDialogVertical = isVolumeDialogVertical,
                        shouldAnimateVisibility = animation is VolumeDialogAnimation.Spring,
                    )
                }

                awaitCancellation()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        context.contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(YasvaraSettings.Secure.VOLUME_PANEL_ON_LEFT),
            false,
            volumePanelOnLeftObserver,
            UserHandle.USER_ALL
        )
        volumePanelOnLeft = Settings.Secure.getIntForUser(
            context.contentResolver, YasvaraSettings.Secure.VOLUME_PANEL_ON_LEFT,
            0, UserHandle.USER_CURRENT
        ) != 0
        applyLayoutAndGravity()
        if (customRendererProvider != null) {
            window?.decorView?.viewTreeObserver?.addOnComputeInternalInsetsListener(
                customInternalInsetsListener
            )
        }
    }

    override fun onStop() {
        super.onStop()
        if (customRendererProvider != null) {
            window?.decorView?.viewTreeObserver?.removeOnComputeInternalInsetsListener(
                customInternalInsetsListener
            )
        }
        context.contentResolver.unregisterContentObserver(volumePanelOnLeftObserver)
    }

    /**
     * NOTE: This will be called with ACTION_OUTSIDE MotionEvents for touches that occur outside of
     * the touchable region of the volume dialog (as returned by [.onComputeInternalInsets]) even if
     * those touches occurred within the bounds of the volume dialog.
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isShowing) {
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                visibilityInteractor.dismissDialog(Events.DISMISS_REASON_TOUCH_OUTSIDE)
                return true
            }
        }
        return false
    }

    @AssistedFactory
    interface Factory {
        fun create(isVolumeDialogVertical: Boolean, animation: VolumeDialogAnimation): VolumeDialog
    }
}
