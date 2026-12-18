/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.statusbar

import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import androidx.lifecycle.lifecycleScope
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.res.R
import com.android.systemui.statusbar.StatusBarIconView
import kotlinx.coroutines.launch

/**
 * The system icons of the status bar (alarm, Do Not Disturb, ringer, Bluetooth and the like) in
 * the icon sets that redraw them: ColorOS 16 uses authentic ColorOS 16 vectors, HyperOS 4 uses
 * authentic HyperOS 4 vectors, Outline uses Material Symbols Outlined, and Thin uses Material
 * Symbols Rounded at weight 200. `aosp` and any icon without a counterpart keep the stock drawable.
 */
object YasSlotIcons {
    private data class SlotIconEntry(
        val outline: Int = 0,
        val thin: Int = 0,
        val cos: Int = outline,
        val hos: Int = outline,
    )

    private val alarmEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_alarm,
            thin = R.drawable.yas_sb_thin_alarm,
            cos = R.drawable.yas_sb_cos_alarm,
            hos = R.drawable.yas_sb_hos_alarm,
        )
    private val dndEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_do_not_disturb_on,
            thin = R.drawable.yas_sb_thin_do_not_disturb_on,
            cos = R.drawable.yas_sb_cos_dnd,
            hos = R.drawable.yas_sb_hos_dnd,
        )
    private val vibrateEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_vibration,
            thin = R.drawable.yas_sb_thin_vibration,
            cos = R.drawable.yas_sb_cos_vibrate,
            hos = R.drawable.yas_sb_hos_vibrate,
        )
    private val silentEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_notifications_off,
            thin = R.drawable.yas_sb_thin_notifications_off,
            cos = R.drawable.yas_sb_cos_silent,
            hos = R.drawable.yas_sb_hos_silent,
        )
    private val hotspotEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_wifi_tethering,
            thin = R.drawable.yas_sb_thin_wifi_tethering,
            cos = R.drawable.yas_sb_cos_hotspot,
            hos = R.drawable.yas_sb_hos_hotspot,
        )
    private val dataSaverEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_data_saver_on,
            thin = R.drawable.yas_sb_thin_data_saver_on,
            cos = R.drawable.yas_sb_cos_data_saver,
            hos = R.drawable.yas_sb_hos_data_saver,
        )
    private val vpnEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_vpn_key,
            thin = R.drawable.yas_sb_thin_vpn_key,
            cos = R.drawable.yas_sb_cos_vpn,
            hos = R.drawable.yas_sb_hos_vpn,
        )
    private val airplaneEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_airplanemode_active,
            thin = R.drawable.yas_sb_thin_airplanemode_active,
            cos = R.drawable.yas_sb_cos_airplane,
            hos = R.drawable.yas_sb_hos_airplane,
        )
    private val bluetoothEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_bluetooth_connected,
            thin = R.drawable.yas_sb_thin_bluetooth_connected,
            cos = R.drawable.yas_sb_cos_bluetooth,
            hos = R.drawable.yas_sb_hos_bluetooth,
        )
    private val bluetoothConnectedEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_bluetooth_connected,
            thin = R.drawable.yas_sb_thin_bluetooth_connected,
            cos = R.drawable.yas_sb_cos_bluetooth_connected,
            hos = R.drawable.yas_sb_hos_bluetooth_connected,
        )
    private val locationEntry =
        SlotIconEntry(
            outline = R.drawable.yas_sb_outline_location_on,
            thin = R.drawable.yas_sb_thin_location_on,
            cos = R.drawable.yas_sb_cos_location,
            hos = R.drawable.yas_sb_hos_location,
        )
    private val headsetEntry =
        SlotIconEntry(
            cos = R.drawable.yas_sb_cos_headset,
            hos = R.drawable.yas_sb_hos_headset,
        )
    private val nfcEntry =
        SlotIconEntry(
            cos = R.drawable.yas_sb_cos_nfc,
            hos = R.drawable.yas_sb_hos_nfc,
        )
    private val castEntry =
        SlotIconEntry(
            cos = R.drawable.yas_sb_cos_cast,
            hos = R.drawable.yas_sb_hos_cast,
        )
    private val connectedDisplayEntry =
        SlotIconEntry(
            cos = R.drawable.yas_sb_cos_connected_display,
            hos = R.drawable.yas_sb_hos_connected_display,
        )
    private val workEntry =
        SlotIconEntry(
            cos = R.drawable.yas_sb_cos_work,
            hos = R.drawable.yas_sb_hos_work,
        )
    private val rotatePortraitEntry =
        SlotIconEntry(
            cos = R.drawable.yas_sb_cos_rotate_portrait,
            hos = R.drawable.yas_sb_hos_rotate_portrait,
        )
    private val rotateLandscapeEntry =
        SlotIconEntry(
            cos = R.drawable.yas_sb_cos_rotate_landscape,
            hos = R.drawable.yas_sb_hos_rotate_landscape,
        )

    /** Stock SystemUI icon to its per-style counterparts. */
    private val systemUi: Map<Int, SlotIconEntry> = buildMap {
        put(R.drawable.stat_sys_alarm, alarmEntry)
        put(R.drawable.stat_sys_alarm_dim, alarmEntry)
        put(R.drawable.stat_sys_dnd, dndEntry)
        put(R.drawable.stat_sys_ringer_vibrate, vibrateEntry)
        put(R.drawable.stat_sys_ringer_silent, silentEntry)
        put(R.drawable.stat_sys_hotspot, hotspotEntry)
        put(R.drawable.stat_sys_data_saver, dataSaverEntry)
        put(R.drawable.stat_sys_vpn_ic, vpnEntry)
        put(R.drawable.stat_sys_branded_vpn, vpnEntry)
        put(R.drawable.stat_sys_no_internet_vpn_ic, vpnEntry)
        put(R.drawable.stat_sys_no_internet_branded_vpn, vpnEntry)
        put(R.drawable.stat_sys_airplane_mode, airplaneEntry)
        put(R.drawable.stat_sys_headset, headsetEntry)
        put(R.drawable.stat_sys_headset_mic, headsetEntry)
        put(R.drawable.stat_sys_cast, castEntry)
        put(R.drawable.stat_sys_connected_display, connectedDisplayEntry)
        put(R.drawable.stat_sys_rotate_portrait, rotatePortraitEntry)
        put(R.drawable.stat_sys_rotate_landscape, rotateLandscapeEntry)
        put(R.drawable.stat_sys_tty_mode, SlotIconEntry())
        // The sets draw a connected device without its battery level.
        for (res in listOf(
            R.drawable.stat_sys_data_bluetooth_connected,
            R.drawable.stat_sys_data_bluetooth_connected_battery_0,
            R.drawable.stat_sys_data_bluetooth_connected_battery_1,
            R.drawable.stat_sys_data_bluetooth_connected_battery_2,
            R.drawable.stat_sys_data_bluetooth_connected_battery_3,
            R.drawable.stat_sys_data_bluetooth_connected_battery_4,
            R.drawable.stat_sys_data_bluetooth_connected_battery_5,
            R.drawable.stat_sys_data_bluetooth_connected_battery_6,
            R.drawable.stat_sys_data_bluetooth_connected_battery_7,
            R.drawable.stat_sys_data_bluetooth_connected_battery_8,
            R.drawable.stat_sys_data_bluetooth_connected_battery_9,
        )) {
            put(res, bluetoothConnectedEntry)
        }
    }

    /** Framework icons the status bar shows: location in use. */
    private val framework: Map<Int, SlotIconEntry> =
        mapOf(com.android.internal.R.drawable.perm_group_location to locationEntry)

    /**
     * Slot-name fallbacks for external/framework/mode icons whose resource IDs live outside
     * SystemUI (e.g. NFC service, Android 15–17 Modes/DND, managed profile, unconnected Bluetooth).
     */
    private val bySlot: Map<String, SlotIconEntry> =
        mapOf(
            "nfc" to nfcEntry,
            "zen" to dndEntry,
            "managed_profile" to workEntry,
            "location" to locationEntry,
            "bluetooth" to bluetoothEntry,
        )

    /** [icon] as [view]'s icon set draws it, or null to load it as usual. */
    @JvmStatic
    fun load(view: StatusBarIconView, icon: Icon?): Drawable? {
        if (icon == null) return null
        val style = StatusIconSets.style(StatusIconSets.currentFor(view)) ?: return null
        val entry =
            (if (icon.type == Icon.TYPE_RESOURCE) {
                when (icon.resPackage) {
                    view.context.packageName -> systemUi[icon.resId]
                    "android" -> framework[icon.resId]
                    else -> null
                }
            } else {
                null
            }) ?: view.slot?.let { bySlot[it] } ?: return null
        val res =
            when (style) {
                IconStyle.COLOROS16 -> entry.cos
                IconStyle.HYPEROS4 -> entry.hos
                IconStyle.OUTLINE,
                IconStyle.IOS -> entry.outline
                IconStyle.THIN -> entry.thin
                else -> 0
            }
        if (res == 0) return null
        return view.context.getDrawable(res)
    }

    /** Reloads [view]'s icon whenever its icon set changes, while it is attached. */
    @JvmStatic
    fun follow(view: StatusBarIconView) {
        view.repeatWhenAttached {
            lifecycleScope.launch {
                StatusIconSets.forSlotsView(view).collect {
                    view.updateDrawable()
                    // The sets' icons have their own intrinsic size.
                    view.maybeUpdateIconScaleDimens()
                    view.requestLayout()
                }
            }
        }
    }
}
