/*
 * Copyright (C) 2023 The Android Open Source Project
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
 *
 */

package com.android.systemui.keyguard.ui.view

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.constraintlayout.widget.ConstraintLayout
import com.android.systemui.keyguard.ui.binder.KeyguardPreviewClockViewBinder
import com.android.systemui.plugins.keyguard.ui.clocks.ClockViewIds
import com.android.systemui.res.R
import com.android.systemui.shared.R as sharedR
import com.android.systemui.yasvara.DepthSubjectView
import com.android.systemui.yasvara.LockLayout

/** Provides a container for all keyguard ui content. */
class KeyguardRootView(
    context: Context,
    attrs: AttributeSet?,
) :
    ConstraintLayout(
        context,
        attrs,
    ) {

    /**
     * Photoshop-style Front -> Back layer stack controlling child paint order (reversed for
     * Android Canvas Back -> Front drawing). Updating this re-orders the lock screen in 1 frame.
     */
    var yasLayerOrder: List<String> = LockLayout.DEFAULT_LAYER_ORDER
        set(value) {
            val next = if (value.isEmpty()) LockLayout.DEFAULT_LAYER_ORDER else value
            if (field == next) return
            field = next
            invalidateDrawingOrder()
        }

    private var drawingOrder: IntArray? = null

    init {
        clipChildren = false
        clipToPadding = false
    }

    /** Rebuilds the drawing order on the next frame; called when views or Z-order change. */
    fun invalidateDrawingOrder() {
        drawingOrder = null
        isChildrenDrawingOrderEnabled = childCount > 1
        invalidate()
    }

    override fun onViewAdded(view: View?) {
        super.onViewAdded(view)
        invalidateDrawingOrder()
    }

    override fun onViewRemoved(view: View?) {
        super.onViewRemoved(view)
        invalidateDrawingOrder()
    }

    override fun getChildDrawingOrder(childCount: Int, drawingPosition: Int): Int {
        val order = drawingOrder?.takeIf { it.size == childCount }
            ?: buildDrawingOrder(childCount).also { drawingOrder = it }
        return order[drawingPosition]
    }

    /**
     * Sorts children from Back -> Front using [yasLayerOrder] (which is stored Front -> Back).
     * Unmapped views preserve their relative child order behind managed foreground elements, and
     * any AOD backdrop tagged `"yas_aod_backdrop"` always paints first (furthest back).
     */
    private fun buildDrawingOrder(count: Int): IntArray {
        val effectiveOrder = resolveEffectiveFrontToBackOrder(count)
        // Reverse Front -> Back into Android Canvas Back -> Front ranks (0 = backmost managed layer)
        val backToFront = effectiveOrder.asReversed()
        val ranks = IntArray(count)
        for (i in 0 until count) {
            val child = getChildAt(i)
            ranks[i] =
                if (child.tag == "yas_aod_backdrop") {
                    -2
                } else {
                    val key = layerKeyFor(child)
                    if (key == null) {
                        -1
                    } else {
                        val idx = backToFront.indexOf(key)
                        if (idx >= 0) idx else -1
                    }
                }
        }
        val indices = (0 until count).toMutableList()
        indices.sortWith(compareBy<Int> { ranks[it] }.thenBy { it })
        return indices.toIntArray()
    }

    private fun resolveEffectiveFrontToBackOrder(count: Int): List<String> {
        if (yasLayerOrder != LockLayout.DEFAULT_LAYER_ORDER) {
            return yasLayerOrder
        }
        // Under default layer order, respect DepthSubjectView's AUTO / FRONT clock preference.
        val subjectView =
            (0 until count).map { getChildAt(it) }.firstOrNull { it is DepthSubjectView }
                as? DepthSubjectView ?: return yasLayerOrder
        if (!subjectView.isClockBehind) {
            val mutable = yasLayerOrder.toMutableList()
            val clockIdx = mutable.indexOf("clock")
            val subjectIdx = mutable.indexOf("depthSubject")
            if (clockIdx > subjectIdx && subjectIdx >= 0) {
                mutable.removeAt(clockIdx)
                mutable.add(subjectIdx, "clock")
                return mutable
            }
        }
        return yasLayerOrder
    }

    private fun layerKeyFor(child: View): String? {
        val tag = child.tag as? String
        if (tag != null) {
            if (tag.startsWith("yas_sticker:")) {
                return tag.removePrefix("yas_")
            }
            when (tag) {
                "yas_clock", "yas_aod_clock" -> return "clock"
                "yas_charging" -> return "charging"
                "yas_udfps" -> return "udfps"
                "yas_notifications" -> return "notifications"
            }
        }
        if (child is DepthSubjectView || child.id == DepthSubjectView.VIEW_ID) {
            return "depthSubject"
        }
        return when (child.id) {
            ClockViewIds.LOCKSCREEN_CLOCK_VIEW_LARGE,
            ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL -> "clock"

            R.id.keyguard_slice_view,
            sharedR.id.date_smartspace_view,
            sharedR.id.date_smartspace_view_large,
            sharedR.id.weather_smartspace_view,
            sharedR.id.weather_smartspace_view_large,
            sharedR.id.bc_smartspace_view -> "date"

            R.id.aod_notification_icon_container,
            R.id.nssl_placeholder -> "notifications"

            R.id.keyguard_indication_area,
            R.id.ambient_indication_container -> "charging"

            R.id.start_button,
            R.id.end_button -> "shortcuts"

            R.id.device_entry_icon_view,
            KeyguardPreviewClockViewBinder.lockViewId -> "udfps"

            else -> null
        }
    }
}
