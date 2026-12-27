/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.lockscreen

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.net.Uri
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import androidx.constraintlayout.widget.ConstraintLayout
import com.android.systemui.keyguard.ui.view.KeyguardRootView
import com.android.systemui.yasvara.ClockTransform
import com.android.systemui.yasvara.DepthSubjectView
import kotlin.math.abs
import kotlin.math.min

/**
 * Manages asynchronous bitmap decoding, LRU caching, and `KeyguardRootView` child attachment for
 * user-uploaded Lock Screen / AOD photo stickers.
 */
object LockStickerHost {
    private const val TAG_STICKER_URI = 0x7F590003
    private const val TAG_STICKER_CORNER = 0x7F590004

    private val stickerBitmapCache =
        object : LruCache<String, Bitmap>(4 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                (value.allocationByteCount / 1024).coerceAtLeast(1)
        }

    private val stickerLoader =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "YasStickerDecode").apply { isDaemon = true }
        }

    fun trimCache() {
        stickerBitmapCache.evictAll()
    }

    /**
     * Synchronizes all user-uploaded photo/PNG stickers inside [root] (`KeyguardRootView` on both
     * the real lockscreen/AOD and `KeyguardPreviewRenderer`).
     */
    fun syncStickers(
        root: ViewGroup,
        transform: ClockTransform,
        dozeAmount: Float = 0f,
        onBoundsReady: (() -> Unit)? = null,
    ) {
        val desiredTags = transform.stickers.map { it.viewTag }.toSet()
        for (i in root.childCount - 1 downTo 0) {
            val child = root.getChildAt(i)
            val tag = child.tag as? String ?: continue
            if (tag.startsWith("yas_sticker:") && tag !in desiredTags) {
                root.removeViewAt(i)
            }
        }
        if (transform.stickers.isEmpty()) return

        val d = root.resources.displayMetrics.density
        val doze = dozeAmount.coerceIn(0f, 1f)
        var addedOrResized = false

        for (s in transform.stickers) {
            var iv = root.findViewWithTag<ImageView>(s.viewTag)
            val layoutPx = (s.sizeDp * d).toInt().coerceAtLeast(1)
            if (iv == null) {
                iv = ImageView(root.context).apply {
                    id = View.generateViewId()
                    tag = s.viewTag
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                    isClickable = false
                    isFocusable = false
                }
                val lp =
                    if (root is ConstraintLayout) {
                        ConstraintLayout.LayoutParams(layoutPx, layoutPx).apply {
                            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                            topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                            bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                        }
                    } else {
                        ViewGroup.LayoutParams(layoutPx, layoutPx)
                    }
                root.addView(iv, lp)
                addedOrResized = true
            } else {
                val lp = iv.layoutParams
                if (lp != null && (lp.width != layoutPx || lp.height != layoutPx)) {
                    lp.width = layoutPx
                    lp.height = layoutPx
                    iv.layoutParams = lp
                    addedOrResized = true
                }
            }

            val prevCorner = iv.getTag(TAG_STICKER_CORNER) as? Float
            if (prevCorner != s.cornerDp) {
                iv.setTag(TAG_STICKER_CORNER, s.cornerDp)
                if (s.cornerDp > 0.5f) {
                    val radiusPx = s.cornerDp * d
                    val isCircle = s.cornerDp >= 500f
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.clipToOutline = true
                    iv.outlineProvider =
                        object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: Outline) {
                                val r =
                                    if (isCircle) min(view.width, view.height) * 0.5f
                                    else min(radiusPx, min(view.width, view.height) * 0.5f)
                                outline.setRoundRect(0, 0, view.width, view.height, r)
                            }
                        }
                } else {
                    iv.scaleType = ImageView.ScaleType.FIT_CENTER
                    iv.clipToOutline = false
                    iv.outlineProvider = ViewOutlineProvider.BACKGROUND
                }
            }

            val normalizedUri = DepthSubjectView.normalizeStudioMediaUri(s.uri)
            val effScale = maxOf(1f, abs(s.scaleX), abs(s.scaleY))
            val targetPx = (s.sizeDp * d * effScale).toInt().coerceIn(1, 1024)
            val cacheKey = "$normalizedUri@$targetPx"
            val boundKey = iv.getTag(TAG_STICKER_URI) as? String
            if (boundKey != cacheKey) {
                iv.setTag(TAG_STICKER_URI, cacheKey)
                val cached = stickerBitmapCache.get(cacheKey)
                if (cached != null && !cached.isRecycled) {
                    iv.setImageBitmap(cached)
                } else {
                    val targetView = iv
                    val uriStr = normalizedUri
                    val keyStr = cacheKey
                    val maxDim = targetPx
                    val appCtx = root.context.applicationContext
                    stickerLoader.execute {
                        val bmp =
                            runCatching {
                                val parsedUri = Uri.parse(uriStr)
                                val bounds =
                                    BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                appCtx.contentResolver.openInputStream(parsedUri)?.use {
                                    BitmapFactory.decodeStream(it, null, bounds)
                                }
                                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                                    return@runCatching null
                                }
                                var sample = 1
                                while (
                                    (bounds.outWidth / (sample * 2)) >= maxDim &&
                                        (bounds.outHeight / (sample * 2)) >= maxDim
                                ) {
                                    sample *= 2
                                }
                                val decodeOpts =
                                    BitmapFactory.Options().apply { inSampleSize = sample }
                                val decoded =
                                    appCtx.contentResolver.openInputStream(parsedUri)?.use {
                                        BitmapFactory.decodeStream(it, null, decodeOpts)
                                    } ?: return@runCatching null
                                if (decoded.width > maxDim || decoded.height > maxDim) {
                                    val scale =
                                        min(
                                            maxDim.toFloat() / decoded.width,
                                            maxDim.toFloat() / decoded.height,
                                        )
                                    val outW = (decoded.width * scale).toInt().coerceAtLeast(1)
                                    val outH = (decoded.height * scale).toInt().coerceAtLeast(1)
                                    val scaled = Bitmap.createScaledBitmap(decoded, outW, outH, true)
                                    if (scaled !== decoded) decoded.recycle()
                                    scaled
                                } else {
                                    decoded
                                }
                            }.getOrNull()
                        if (bmp != null) {
                            stickerBitmapCache.put(keyStr, bmp)
                            targetView.post {
                                if (targetView.getTag(TAG_STICKER_URI) == keyStr) {
                                    targetView.setImageBitmap(bmp)
                                    onBoundsReady?.invoke()
                                }
                            }
                        } else {
                            targetView.post {
                                if (targetView.getTag(TAG_STICKER_URI) == keyStr) {
                                    targetView.setTag(TAG_STICKER_URI, null)
                                }
                            }
                        }
                    }
                }
            }

            if (iv.width > 0 && iv.height > 0) {
                val px = iv.width * 0.5f
                val py = iv.height * 0.5f
                if (abs(iv.pivotX - px) > 0.01f) iv.pivotX = px
                if (abs(iv.pivotY - py) > 0.01f) iv.pivotY = py
            }
            val stx = s.offsetXDp * d
            val sty = s.offsetYDp * d
            if (abs(iv.translationX - stx) > 0.01f) iv.translationX = stx
            if (abs(iv.translationY - sty) > 0.01f) iv.translationY = sty
            if (abs(iv.scaleX - s.scaleX) > 0.0005f) iv.scaleX = s.scaleX
            if (abs(iv.scaleY - s.scaleY) > 0.0005f) iv.scaleY = s.scaleY
            if (abs(iv.rotation - s.rotationDeg) > 0.01f) iv.rotation = s.rotationDeg

            val lockVis = if (s.showInLock) 1f else 0f
            val aodVis = if (s.showInAod) 1f else 0f
            val modeAlpha = lockVis * (1f - doze) + aodVis * doze
            val hidden = s.layerId in transform.hiddenLayers
            val wantAlpha = if (hidden) 0f else (s.opacity * modeAlpha).coerceIn(0f, 1f)
            val wantVis = if (hidden || modeAlpha <= 0.01f) View.INVISIBLE else View.VISIBLE
            if (abs(iv.alpha - wantAlpha) > 0.001f) iv.alpha = wantAlpha
            if (iv.visibility != wantVis) iv.visibility = wantVis
        }
        if (addedOrResized && root is KeyguardRootView) {
            root.invalidateDrawingOrder()
        }
    }
}
