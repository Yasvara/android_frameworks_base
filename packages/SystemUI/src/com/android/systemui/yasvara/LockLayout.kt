/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara

import android.os.UserHandle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.keyguard.domain.interactor.KeyguardBlueprintInteractor
import com.android.systemui.keyguard.ui.view.KeyguardRootView
import com.android.systemui.keyguard.ui.view.layout.blueprints.transitions.IntraBlueprintTransition
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.util.settings.SettingsProxyExt.observerFlow
import com.android.systemui.yasvara.lockscreen.LockStickerHost
import com.android.systemui.yasvara.lockscreen.LockViewApplier
import dagger.Lazy
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Thin `CoreStartable` observing Lock Screen placement & transform settings and exposing live
 * flows to keyguard sections. All transform model codecs, view applicators, and sticker caching
 * live in `com.android.systemui.yasvara.lockscreen.*`.
 */
@SysUISingleton
class LockLayout
@Inject
constructor(
    private val secureSettings: SecureSettings,
    private val safeMode: LockSafeMode,
    private val blueprintInteractor: Lazy<KeyguardBlueprintInteractor>,
    @Application private val scope: CoroutineScope,
    @Background private val background: CoroutineDispatcher,
) : CoreStartable {

    val clockPlacement: StateFlow<ClockPlacement> =
        merge(
                secureSettings.observerFlow(UserHandle.USER_ALL, KEY_CLOCK_PLACEMENT).map { Unit },
                safeMode.isActiveFlow.drop(1).map { Unit },
            )
            .map { readClockPlacement() }
            .flowOn(background)
            .stateIn(scope, SharingStarted.Eagerly, readClockPlacement())

    val clockTransform: StateFlow<ClockTransform> =
        merge(
                secureSettings.observerFlow(UserHandle.USER_ALL, KEY_CLOCK_TRANSFORM).map { Unit },
                safeMode.isActiveFlow.drop(1).map { Unit },
            )
            .map { readClockTransform() }
            .flowOn(background)
            .stateIn(scope, SharingStarted.Eagerly, readClockTransform())

    override fun start() {
        liveTransform.value = clockTransform.value
        scope.launch {
            clockTransform.collect { liveTransform.value = it }
        }
        scope.launch {
            combine(clockPlacement, clockTransform) { p, t -> p to t }.drop(1).collect { refresh() }
        }
        scope.launch {
            secureSettings
                .observerFlow(UserHandle.USER_ALL, Settings.Secure.LOCK_SCREEN_CUSTOM_CLOCK_FACE)
                .flowOn(background)
                .collect { refresh() }
        }
    }

    private fun refresh() {
        blueprintInteractor.get().refreshBlueprint(IntraBlueprintTransition.Type.DefaultTransition)
    }

    private fun readClockPlacement(): ClockPlacement {
        if (safeMode.isActive) return ClockPlacement.TOP
        val raw = secureSettings.getIntForUser(KEY_CLOCK_PLACEMENT, 0, UserHandle.USER_CURRENT)
        return ClockPlacement.entries.getOrElse(raw) { ClockPlacement.TOP }
    }

    private fun readClockTransform(): ClockTransform {
        if (safeMode.isActive) return ClockTransform.DEFAULT
        return ClockTransform.parse(
            secureSettings.getStringForUser(KEY_CLOCK_TRANSFORM, UserHandle.USER_CURRENT)
        )
    }

    companion object {
        const val KEY_CLOCK_PLACEMENT = "yasvara_lock_clock_placement"
        const val KEY_CLOCK_TRANSFORM = "yasvara_lock_clock_transform"

        /** Default Photoshop Front -> Back layer order for the lock screen canvas. */
        val DEFAULT_LAYER_ORDER: List<String> = YAS_DEFAULT_LAYER_ORDER

        /** Live static state flow observed directly by KeyguardRootViewBinder at 120 Hz. */
        val liveTransform = MutableStateFlow(ClockTransform.DEFAULT)

        /** Live doze amount (0 awake .. 1 full AOD) updated continuously by ClockEventController & DepthSubjectSection. */
        val liveDozeAmount = MutableStateFlow(0f)

        /** Authoritative live transform already smoothly interpolated for current AOD doze amount. */
        val effectiveLiveTransform: ClockTransform
            get() = liveTransform.value.interpolatedForDoze(liveDozeAmount.value)

        /** True when the user chose to hide the top status bar on the Lock Screen. */
        @JvmStatic
        fun isLockStatusBarHidden(): Boolean = "status_bar" in liveTransform.value.hiddenLayers

        /** Vertical bias of the large clock between the top of the screen and the lock icon. */
        fun ClockPlacement.largeClockBias() = if (this == ClockPlacement.BOTTOM) 1f else 0.5f

        @JvmStatic
        @JvmOverloads
        fun applyDateTransform(
            root: ViewGroup,
            transform: ClockTransform,
            baseTxPx: Float = 0f,
            baseTyPx: Float = 0f,
            aodDateStyleOverride: String? = null,
        ) = LockViewApplier.applyDateTransform(root, transform, baseTxPx, baseTyPx, aodDateStyleOverride)

        @JvmStatic
        fun applyChargingTransform(chargeView: View?, transform: ClockTransform) =
            LockViewApplier.applyChargingTransform(chargeView, transform)

        /** Java-friendly convenience hook for KeyguardIndicationController. */
        @JvmStatic
        fun applyLiveChargingTransform(chargeView: View?) =
            LockViewApplier.applyChargingTransform(chargeView, liveTransform.value)

        @JvmStatic
        fun applyShortcutsTransform(root: ViewGroup, transform: ClockTransform) =
            LockViewApplier.applyShortcutsTransform(root, transform)

        @JvmStatic
        fun applyUdfpsTransform(udfpsView: View?, transform: ClockTransform) =
            LockViewApplier.applyUdfpsTransform(udfpsView, transform)

        @JvmStatic
        @JvmOverloads
        fun applyNotifTransform(
            notifView: View?,
            transform: ClockTransform,
            keyguardVisible: Boolean = true,
        ) = LockViewApplier.applyNotifTransform(notifView, transform, keyguardVisible)

        @JvmStatic
        @JvmOverloads
        fun applyAodNotifTransform(
            aodNotifView: View?,
            transform: ClockTransform,
            baseTxPx: Float = 0f,
            baseTyPx: Float = 0f,
        ) = LockViewApplier.applyAodNotifTransform(aodNotifView, transform, baseTxPx, baseTyPx)

        @JvmStatic
        fun trimStickerCache() = LockStickerHost.trimCache()

        @JvmStatic
        @JvmOverloads
        fun syncStickers(
            root: ViewGroup,
            transform: ClockTransform,
            dozeAmount: Float = 0f,
            onBoundsReady: (() -> Unit)? = null,
        ) = LockStickerHost.syncStickers(root, transform, dozeAmount, onBoundsReady)

        @JvmStatic
        fun applyLayerOrder(root: KeyguardRootView, transform: ClockTransform) =
            LockViewApplier.applyLayerOrder(root, transform)
    }
}
