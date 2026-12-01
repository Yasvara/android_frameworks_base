/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.media.AudioManager
import android.os.Handler
import androidx.compose.runtime.Immutable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.plugins.VolumeDialogController
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Snapshot of primary + multi-stream audio volume for HyperOS 4 Control Center. */
@Immutable
data class YasVolumeUiState(
    val musicLevel: Int = 0,
    val musicMin: Int = 0,
    val musicMax: Int = 15,
    val musicMuted: Boolean = false,
    val ringLevel: Int = 0,
    val ringMax: Int = 7,
    val alarmLevel: Int = 0,
    val alarmMax: Int = 7,
    val ringerMode: Int = AudioManager.RINGER_MODE_NORMAL,
) {
    val musicFraction: Float
        get() {
            val span = (musicMax - musicMin).coerceAtLeast(1)
            return ((musicLevel - musicMin).toFloat() / span.toFloat()).coerceIn(0f, 1f)
        }

    val ringFraction: Float
        get() = (ringLevel.toFloat() / ringMax.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)

    val alarmFraction: Float
        get() = (alarmLevel.toFloat() / alarmMax.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
}

/**
 * Lifecycle-safe wrapper over SystemUI's [VolumeDialogController] for HyperOS 4's vertical volume
 * slider and long-press multi-stream detail sheet.
 *
 * Registers callbacks ONLY while actively collected (0 overhead when AOSP QS style is active).
 */
@SysUISingleton
class YasControlCenterVolumeInteractor
@Inject
constructor(
    private val volumeDialogController: VolumeDialogController,
    @Main private val mainHandler: Handler,
) {
    val state: Flow<YasVolumeUiState> =
        callbackFlow {
                val callback =
                    object : VolumeDialogController.Callbacks {
                        override fun onStateChanged(state: VolumeDialogController.State?) {
                            if (state != null) {
                                trySend(state.toUiState())
                            }
                        }

                        override fun onShowRequested(
                            reason: Int,
                            keyguardLocked: Boolean,
                            lockTaskModeState: Int,
                        ) {}

                        override fun onDismissRequested(reason: Int) {}

                        override fun onLayoutDirectionChanged(layoutDirection: Int) {}

                        override fun onConfigurationChanged() {}

                        override fun onShowVibrateHint() {}

                        override fun onShowSilentHint() {}

                        override fun onScreenOff() {}

                        override fun onShowSafetyWarning(flags: Int) {}

                        override fun onAccessibilityModeChanged(showA11yStream: Boolean?) {}

                        override fun onCaptionComponentStateChanged(
                            isComponentEnabled: Boolean?,
                            fromTooltip: Boolean?,
                        ) {}

                        override fun onCaptionEnabledStateChanged(
                            isEnabled: Boolean?,
                            checkBeforeSwitch: Boolean?,
                        ) {}

                        override fun onShowCsdWarning(csdWarning: Int, durationMs: Int) {}

                        override fun onVolumeChangedFromKey() {}
                    }
                volumeDialogController.addCallback(callback, mainHandler)
                volumeDialogController.getState()
                awaitClose { volumeDialogController.removeCallback(callback) }
            }
            .distinctUntilChanged()

    fun setStreamFraction(stream: Int, fraction: Float, min: Int, max: Int) {
        val clamped = fraction.coerceIn(0f, 1f)
        val level = (min + (max - min) * clamped).roundToInt().coerceIn(min, max)
        volumeDialogController.setActiveStream(stream, false)
        volumeDialogController.setStreamVolume(stream, level, false)
        volumeDialogController.userActivity()
    }

    fun toggleMuteMusic(current: YasVolumeUiState) {
        if (current.musicMuted || current.musicLevel <= current.musicMin) {
            val restore = ((current.musicMax - current.musicMin) * 0.4f).roundToInt().coerceAtLeast(1)
            volumeDialogController.setStreamVolume(AudioManager.STREAM_MUSIC, restore, false)
        } else {
            volumeDialogController.setStreamVolume(AudioManager.STREAM_MUSIC, current.musicMin, false)
        }
        volumeDialogController.userActivity()
    }

    fun setRingerMode(mode: Int) {
        volumeDialogController.setRingerMode(mode, false)
        volumeDialogController.userActivity()
    }

    fun cycleRingerMode(currentMode: Int) {
        val next =
            when (currentMode) {
                AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
                AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_SILENT
                else -> AudioManager.RINGER_MODE_NORMAL
            }
        setRingerMode(next)
    }

    private fun VolumeDialogController.State.toUiState(): YasVolumeUiState {
        val music = states.get(AudioManager.STREAM_MUSIC)
        val ring = states.get(AudioManager.STREAM_RING)
        val alarm = states.get(AudioManager.STREAM_ALARM)
        return YasVolumeUiState(
            musicLevel = music?.level ?: 0,
            musicMin = music?.levelMin ?: 0,
            musicMax = (music?.levelMax ?: 15).coerceAtLeast(1),
            musicMuted = music?.muted == true || (music?.level ?: 0) <= (music?.levelMin ?: 0),
            ringLevel = ring?.level ?: 0,
            ringMax = (ring?.levelMax ?: 7).coerceAtLeast(1),
            alarmLevel = alarm?.level ?: 0,
            alarmMax = (alarm?.levelMax ?: 7).coerceAtLeast(1),
            ringerMode = ringerModeInternal,
        )
    }
}
