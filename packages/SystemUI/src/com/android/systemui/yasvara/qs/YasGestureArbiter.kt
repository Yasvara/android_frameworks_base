/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs

import android.graphics.RectF
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.theme.YasKacaState
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max

/**
 * Lock-free gesture arbitration coordinator shared between SystemUI's shade touch controller and
 * custom Control Center skins (ColorOS 16 / HyperOS 4).
 */
object YasGestureArbiter {

    enum class State {
        IDLE,
        PENDING,
        SLIDER_OWNED,
        PAGER_OWNED,
        NOTIF_SWIPE_OWNED,
        HORIZONTAL_SWITCH,
        VERTICAL_DISMISS,
        VERTICAL_SCROLL,
        PASSTHROUGH,
    }

    @Volatile var state: State = State.IDLE
    @JvmField @Volatile var isPagerOwned: Boolean = false
    @JvmField @Volatile var isNotifSwipeOwned: Boolean = false

    private val sliderBounds = ConcurrentHashMap<String, RectF>()

    @Volatile private var pagerBounds: RectF? = null
    @Volatile private var pagerCurrentPage: Int = 0
    @Volatile private var pagerPageCount: Int = 1

    @Volatile private var verticalCanScrollUp: Boolean = false
    @Volatile private var verticalCanScrollDown: Boolean = false
    @Volatile var isEditing: Boolean = false

    fun registerSlider(id: String, boundsInWindow: RectF) {
        sliderBounds[id] = RectF(boundsInWindow)
    }

    fun unregisterSlider(id: String) {
        sliderBounds.remove(id)
    }

    fun updatePagerState(boundsInWindow: RectF?, currentPage: Int, pageCount: Int) {
        pagerBounds = boundsInWindow?.let { RectF(it) }
        pagerCurrentPage = currentPage
        pagerPageCount = pageCount
    }

    fun updateVerticalScrollState(canScrollUp: Boolean, canScrollDown: Boolean) {
        verticalCanScrollUp = canScrollUp
        verticalCanScrollDown = canScrollDown
    }

    fun isPointInSlider(rawX: Float, rawY: Float): Boolean {
        for (bounds in sliderBounds.values) {
            if (bounds.contains(rawX, rawY)) {
                return true
            }
        }
        return false
    }

    fun isPointInPagerNonZeroPage(rawX: Float, rawY: Float): Boolean {
        if (pagerCurrentPage <= 0 || pagerPageCount <= 1) {
            return false
        }
        val bounds = pagerBounds ?: return false
        return bounds.contains(rawX, rawY)
    }

    @JvmStatic
    fun shouldYieldToPager(rawX: Float, rawY: Float, dx: Float): Boolean {
        if (pagerPageCount <= 1) {
            return false
        }
        val bounds = pagerBounds ?: return false
        if (!bounds.contains(rawX, rawY)) {
            return false
        }
        return (dx < 0f && pagerCurrentPage < pagerPageCount - 1) ||
            (dx > 0f && pagerCurrentPage > 0)
    }

    @JvmStatic
    fun setPagerOwned(active: Boolean) {
        isPagerOwned = active
        if (active) {
            state = State.PAGER_OWNED
        } else if (state == State.PAGER_OWNED) {
            state = State.IDLE
        }
    }

    @JvmStatic
    fun setNotifSwipeOwned(active: Boolean) {
        isNotifSwipeOwned = active
        if (active) {
            state = State.NOTIF_SWIPE_OWNED
        } else if (state == State.NOTIF_SWIPE_OWNED) {
            state = State.IDLE
        }
    }

    fun shouldCommitVerticalDismiss(
        dy: Float,
        vyPxPerSec: Float,
        panelHeightPx: Float,
        density: Float,
    ): Boolean {
        return vyPxPerSec < -350f * density || -dy >= max(88f * density, panelHeightPx * 0.14f)
    }

    fun isVerticalDismissCone(dx: Float, dy: Float): Boolean {
        return abs(dy) > abs(dx)
    }

    fun isHorizontalSwitchCone(dx: Float, dy: Float, touchSlop: Float): Boolean {
        return abs(dx) >= touchSlop * 0.75f && abs(dx) > abs(dy)
    }

    fun canYieldUpwardSwipe(): Boolean {
        return !verticalCanScrollDown
    }

    fun canYieldDownwardSwipe(): Boolean {
        return !verticalCanScrollUp
    }

    @JvmStatic
    fun shouldAllowDisallowIntercept(): Boolean {
        return isEditing ||
            YasQsKeyguardGuard.editSessionActive.value ||
            isPagerOwned ||
            isNotifSwipeOwned ||
            state == State.SLIDER_OWNED ||
            state == State.PAGER_OWNED ||
            state == State.NOTIF_SWIPE_OWNED ||
            YasKacaState.isSliderDragging ||
            (state == State.VERTICAL_SCROLL &&
                (!canYieldUpwardSwipe() || !canYieldDownwardSwipe()))
    }

    fun reset() {
        isPagerOwned = false
        isNotifSwipeOwned = false
        state = State.IDLE
    }
}
