/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skin

import com.android.systemui.yasvara.powermenu.HyperOs4PowerMenuRenderer
import com.android.systemui.yasvara.qs.hyperos4.HyperOs4QsRenderer
import com.android.systemui.yasvara.skins.coloros.ColorOsPowerMenuRenderer
import com.android.systemui.yasvara.skins.coloros.ColorOsQsRenderer
import com.android.systemui.yasvara.skins.coloros.ColorOsVolumeRenderer
import com.android.systemui.yasvara.skins.ios27.lockscreen.Ios27BouncerSkin
import com.android.systemui.yasvara.skins.ios27.lockscreen.Ios27LockscreenSkin
import com.android.systemui.yasvara.skins.ios27.powermenu.Ios27PowerMenuRenderer
import com.android.systemui.yasvara.skins.ios27.qs.Ios27QsRenderer
import com.android.systemui.yasvara.skins.ios27.volume.Ios27VolumeRenderer
import com.android.systemui.yasvara.theme.YasLockscreenStyles
import com.android.systemui.yasvara.theme.YasPowerMenuStyles
import com.android.systemui.yasvara.theme.YasQsStyles
import com.android.systemui.yasvara.theme.YasVolumeDialogStyles
import com.android.systemui.yasvara.volume.HyperOs4VolumeRenderer
import dagger.Binds
import dagger.Module
import dagger.multibindings.IntoMap
import dagger.multibindings.Multibinds
import dagger.multibindings.StringKey

/**
 * Lazy Dagger multibinding registry for all pluggable Yasvara OEM skins (`hyperos4`, `coloros`,
 * future OEM skins).
 *
 * Consumers inject `Map<String, @JvmSuppressWildcards Provider<...>>` so selecting `"aosp"`
 * performs a single `null` map lookup with **ZERO object allocations and ZERO overhead**.
 * Adding a new OEM skin requires ONLY binding into this module — ZERO edits to AOSP files.
 */
@Module
interface YasSkinModule {

    // ── Quick Settings / Control Center Skins ────────────────────────────────
    @Binds
    @IntoMap
    @StringKey(YasQsStyles.HYPEROS4)
    fun bindHyperOs4Qs(impl: HyperOs4QsRenderer): YasQsRenderer

    @Binds
    @IntoMap
    @StringKey(YasQsStyles.COLOROS)
    fun bindColorOsQs(impl: ColorOsQsRenderer): YasQsRenderer

    @Binds
    @IntoMap
    @StringKey(YasQsStyles.IOS27)
    fun bindIos27Qs(impl: Ios27QsRenderer): YasQsRenderer

    // ── Volume Dialog Skins ──────────────────────────────────────────────────
    @Binds
    @IntoMap
    @StringKey(YasVolumeDialogStyles.HYPEROS4)
    fun bindHyperOs4Volume(impl: HyperOs4VolumeRenderer): YasVolumeRenderer

    @Binds
    @IntoMap
    @StringKey(YasVolumeDialogStyles.COLOROS)
    fun bindColorOsVolume(impl: ColorOsVolumeRenderer): YasVolumeRenderer

    @Binds
    @IntoMap
    @StringKey(YasVolumeDialogStyles.IOS27)
    fun bindIos27Volume(impl: Ios27VolumeRenderer): YasVolumeRenderer

    // ── Power Menu Skins ─────────────────────────────────────────────────────
    @Binds
    @IntoMap
    @StringKey(YasPowerMenuStyles.HYPEROS4)
    fun bindHyperOs4PowerMenu(impl: HyperOs4PowerMenuRenderer): YasPowerMenuRenderer

    @Binds
    @IntoMap
    @StringKey(YasPowerMenuStyles.COLOROS)
    fun bindColorOsPowerMenu(impl: ColorOsPowerMenuRenderer): YasPowerMenuRenderer

    @Binds
    @IntoMap
    @StringKey(YasPowerMenuStyles.IOS27)
    fun bindIos27PowerMenu(impl: Ios27PowerMenuRenderer): YasPowerMenuRenderer

    // ── Lock Screen & Bouncer Skins ──────────────────────────────────────────
    @Multibinds
    fun lockscreenSkins(): Map<String, YasLockscreenSkin>

    @Binds
    @IntoMap
    @StringKey(YasLockscreenStyles.IOS27)
    fun bindIos27Lockscreen(impl: Ios27LockscreenSkin): YasLockscreenSkin

    @Multibinds
    fun bouncerSkins(): Map<String, YasBouncerSkin>

    @Binds
    @IntoMap
    @StringKey(YasLockscreenStyles.IOS27)
    fun bindIos27Bouncer(impl: Ios27BouncerSkin): YasBouncerSkin
}
