/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.yasvara.clocks

import android.content.Context
import com.android.systemui.plugins.keyguard.ui.clocks.ClockAssets
import com.android.systemui.plugins.keyguard.ui.clocks.ClockController
import com.android.systemui.plugins.keyguard.ui.clocks.ClockMessageBuffers
import com.android.systemui.plugins.keyguard.ui.clocks.ClockMetadata
import com.android.systemui.plugins.keyguard.ui.clocks.ClockPickerConfig
import com.android.systemui.plugins.keyguard.ui.clocks.ClockProvider
import com.android.systemui.plugins.keyguard.ui.clocks.ClockProviderEventListener
import com.android.systemui.plugins.keyguard.ui.clocks.ClockSettings
import java.util.concurrent.Executor

/**
 * Presents several providers as the one built-in provider SystemUI's clock registry takes. The
 * first provider must offer the default clock. [isEnabled] can hide the others, so their clocks
 * fall back to the default one (as in lock screen safe mode) without losing the user's choice.
 */
class CompositeClockProvider(
    private val primary: ClockProvider,
    private val others: List<ClockProvider>,
    private val isEnabled: () -> Boolean = { true },
) : ClockProvider {
    private val allProviders get() = listOf(primary) + others
    private val activeProviders get() = if (isEnabled()) allProviders else listOf(primary)

    override fun initialize(
        bgExecutor: Executor,
        buffers: ClockMessageBuffers?,
        eventListener: ClockProviderEventListener,
    ) {
        primary.initialize(bgExecutor, buffers, eventListener)
        others.forEach { it.initialize(bgExecutor, buffers, eventListener) }
    }

    // Always expose built-in clock metadata so ClockRegistry registers every Yasvara face at boot,
    // even if safe mode was active at startup; safe mode gates creation in createClock() below.
    override fun getClocks(): List<ClockMetadata> = allProviders.flatMap { it.getClocks() }

    override fun createClock(
        ctx: Context,
        settings: ClockSettings,
        assets: ClockAssets?,
    ): ClockController? {
        val provider = providerOf(settings, activeProviders) ?: return null
        // A face that fails to build must never take the lock screen down with it.
        return runCatching { provider.createClock(ctx, settings, assets) }
            .onFailure { android.util.Log.e(TAG, "Unable to create ${settings.clockId}", it) }
            .getOrNull()
    }

    override fun getClockPickerConfig(settings: ClockSettings): ClockPickerConfig =
        (providerOf(settings, activeProviders) ?: primary).getClockPickerConfig(settings)

    private fun providerOf(settings: ClockSettings, pool: List<ClockProvider>) =
        pool.firstOrNull { provider -> provider.getClocks().any { it.clockId == settings.clockId } }

    private companion object {
        const val TAG = "CompositeClockProvider"
    }
}
