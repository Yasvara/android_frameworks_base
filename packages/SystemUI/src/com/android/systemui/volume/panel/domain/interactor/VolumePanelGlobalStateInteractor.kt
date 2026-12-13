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

package com.android.systemui.volume.panel.domain.interactor

import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.deviceentry.domain.interactor.DeviceEntryInteractor
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.scene.shared.flag.SceneContainerFlag
import com.android.systemui.volume.panel.data.repository.VolumePanelGlobalStateRepository
import com.android.systemui.volume.panel.shared.model.VolumePanelGlobalState
import com.android.systemui.volume.panel.shared.model.VolumePanelGlobalStateChangedSource
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.suspendCancellableCoroutine

@SysUISingleton
class VolumePanelGlobalStateInteractor
@Inject
constructor(
    @param:Application private val coroutineScope: CoroutineScope,
    private val deviceEntryInteractor: DeviceEntryInteractor,
    private val keyguardInteractor: KeyguardInteractor,
    private val repository: VolumePanelGlobalStateRepository,
    private val activityStarter: ActivityStarter,
) {

    val globalState: StateFlow<VolumePanelGlobalState> =
        repository.globalState
            .mapLatest { state ->
                if (state.isVisible) {
                    awaitKeyguard()
                }
                state
            }
            .stateIn(coroutineScope, SharingStarted.Eagerly, VolumePanelGlobalState(false))

    init {
        deviceEntered()
            .onEach { isEntered ->
                if (!isEntered) {
                    setVisible(false, VolumePanelGlobalStateChangedSource.DEVICE_LOCKED)
                }
            }
            .launchIn(coroutineScope)
    }

    fun setVisible(isVisible: Boolean, source: VolumePanelGlobalStateChangedSource) {
        if (isVisible && !isDeviceEnteredNow()) {
            return
        }
        repository.updateVolumePanelState(source) { it.copy(isVisible = isVisible) }
    }

    /**
     * Scene container reports entry through [DeviceEntryInteractor], which only becomes true after
     * [com.android.systemui.scene.shared.model.Scenes.Gone]. That transition never happens when the
     * flag is off, so keyguard visibility is the equivalent synchronous gate.
     */
    private fun isDeviceEnteredNow(): Boolean {
        return if (SceneContainerFlag.isEnabled) {
            deviceEntryInteractor.isDeviceEntered.value
        } else {
            !keyguardInteractor.isKeyguardShowing.value
        }
    }

    private fun deviceEntered(): Flow<Boolean> {
        return if (SceneContainerFlag.isEnabled) {
            deviceEntryInteractor.isDeviceEntered
        } else {
            keyguardInteractor.isKeyguardShowing.map { isShowing -> !isShowing }
        }
    }

    private suspend fun awaitKeyguard() {
        return suspendCancellableCoroutine { continuation ->
            activityStarter.dismissKeyguardThenExecute(
                /* action = */ {
                    if (continuation.isActive) {
                        continuation.resume(Unit)
                    }
                    false
                },
                /* cancel = */ {},
                /* afterKeyguardGone = */ true,
            )
        }
    }
}
