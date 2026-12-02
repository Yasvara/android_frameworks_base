/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.theme

import com.android.systemui.CoreStartable
import com.android.systemui.yasvara.effects.YasSystemEffectsController
import com.android.systemui.yasvara.skin.YasSkinModule
import dagger.Binds
import dagger.Module
import dagger.multibindings.ClassKey
import dagger.multibindings.IntoMap
import org.yasvara.monet.YasSchemeHook

/** The colour and theme features. */
@Module(includes = [YasSkinModule::class])
interface YasThemeModule {
    @Binds
    @IntoMap
    @ClassKey(ThemeSafeMode::class)
    fun bindThemeSafeMode(safeMode: ThemeSafeMode): CoreStartable

    @Binds
    @IntoMap
    @ClassKey(ColorSafeMode::class)
    fun bindColorSafeMode(safeMode: ColorSafeMode): CoreStartable

    @Binds
    @IntoMap
    @ClassKey(StatusIconSetsStarter::class)
    fun bindStatusIconSetsStarter(starter: StatusIconSetsStarter): CoreStartable

    @Binds
    @IntoMap
    @ClassKey(YasKacaSyncStarter::class)
    fun bindYasKacaSyncStarter(starter: YasKacaSyncStarter): CoreStartable

    @Binds
    @IntoMap
    @ClassKey(YasSystemEffectsController::class)
    fun bindYasSystemEffectsController(controller: YasSystemEffectsController): CoreStartable

    @Binds fun bindSchemeHook(hook: YasColorHook): YasSchemeHook
}
