/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.engine

import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.statusbar.StatusBarState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates keyguard gating and teardown for Quick Settings edit sessions and secondary sheets.
 */
object YasQsKeyguardGuard {

    private val stateLock = Any()

    private val _isSecondarySheetOpen = MutableStateFlow(false)

    /** True while an interactive QS secondary sheet (e.g., connectivity/detail panel) is visible. */
    val isSecondarySheetOpen: StateFlow<Boolean> = _isSecondarySheetOpen.asStateFlow()

    private val _editSessionActive = MutableStateFlow(false)

    /** True while a keyguard-cleared QS layout edit session is active. */
    val editSessionActive: StateFlow<Boolean> = _editSessionActive.asStateFlow()

    /** Updates whether a QS secondary sheet is currently open. */
    fun setSecondarySheetOpen(open: Boolean) {
        synchronized(stateLock) {
            _isSecondarySheetOpen.value = open
        }
    }

    /**
     * Returns `true` only when the device is unlocked and not showing the keyguard state.
     * Always returns `false` if [isKeyguardShowing] is `true` or [statusBarState] is
     * [StatusBarState.KEYGUARD].
     */
    fun canRenderEditMode(isKeyguardShowing: Boolean, statusBarState: Int): Boolean {
        if (isKeyguardShowing) return false
        if (statusBarState == StatusBarState.KEYGUARD) return false
        return true
    }

    /**
     * Requests entry into QS edit mode, dismissing keyguard via [activityStarter] when provided.
     */
    fun requestEditMode(activityStarter: ActivityStarter?, onGranted: () -> Unit) {
        if (activityStarter != null) {
            activityStarter.postQSRunnableDismissingKeyguard {
                synchronized(stateLock) {
                    _editSessionActive.value = true
                }
                onGranted()
            }
        } else {
            synchronized(stateLock) {
                _editSessionActive.value = true
            }
            onGranted()
        }
    }

    /**
     * Atomically clears edit-mode and secondary-sheet flags when keyguard engages or the shade
     * collapses, then invokes [onStopEditing].
     */
    fun teardownOnKeyguardOrCollapse(onStopEditing: () -> Unit) {
        synchronized(stateLock) {
            _editSessionActive.value = false
            _isSecondarySheetOpen.value = false
        }
        onStopEditing()
    }
}
