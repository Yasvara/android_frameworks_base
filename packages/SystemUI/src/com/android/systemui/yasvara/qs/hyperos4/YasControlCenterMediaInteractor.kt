/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import androidx.compose.runtime.Immutable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.media.controls.domain.pipeline.MediaDataManager
import com.android.systemui.media.controls.shared.model.MediaData
import com.android.systemui.media.dialog.MediaOutputDialogManager
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.settings.UserTracker
import javax.inject.Inject
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Snapshot of active media playback for HyperOS 4 / ColorOS 16 Media Card & Expanded Sheet. */
@Immutable
data class YasMediaUiState(
    val hasMedia: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val appName: String = "",
    val packageName: String = "",
    val deviceName: String = "",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val artwork: Icon? = null,
    val token: MediaSession.Token? = null,
    val clickIntent: PendingIntent? = null,
    val userId: Int = -1,
    val playPauseRunnable: Runnable? = null,
    val prevRunnable: Runnable? = null,
    val nextRunnable: Runnable? = null,
)

/**
 * Lifecycle-safe wrapper over SystemUI's [MediaDataManager], [MediaSessionManager], and
 * [MediaOutputDialogManager].
 *
 * Immediately seeds already-playing sessions from [MediaSessionManager] on collect so Music/Spotify
 * /YouTube displays live title, artwork, transport, and seekbar right away (0 overhead in AOSP QS).
 */
@SysUISingleton
class YasControlCenterMediaInteractor
@Inject
constructor(
    @Application private val context: Context,
    private val mediaDataManager: MediaDataManager,
    private val mediaOutputDialogManager: MediaOutputDialogManager,
    private val activityStarter: ActivityStarter,
    private val userTracker: UserTracker,
) {
    val state: Flow<YasMediaUiState> =
        callbackFlow {
                val mainHandler = Handler(Looper.getMainLooper())
                val entries = LinkedHashMap<String, MediaData>()
                var activeKey: String? = null
                var activeController: MediaController? = null

                fun downscaleArtwork(bmp: Bitmap): Bitmap {
                    val w = bmp.width
                    val h = bmp.height
                    if (w <= MAX_ARTWORK_PX && h <= MAX_ARTWORK_PX) return bmp
                    val scale = minOf(MAX_ARTWORK_PX.toFloat() / w, MAX_ARTWORK_PX.toFloat() / h)
                    val outW = (w * scale).toInt().coerceAtLeast(1)
                    val outH = (h * scale).toInt().coerceAtLeast(1)
                    return Bitmap.createScaledBitmap(bmp, outW, outH, true)
                }

                fun pruneInactiveEntries() {
                    val inactiveKeys =
                        entries.entries
                            .filter { (k, v) -> k != activeKey && v.isPlaying != true && !v.active }
                            .map { it.key }
                    val excess = inactiveKeys.size - MAX_INACTIVE_ENTRIES
                    if (excess > 0) {
                        for (i in 0 until excess) {
                            entries.remove(inactiveKeys[i])
                        }
                    }
                }

                fun snapshotFromController(ctrl: MediaController): YasMediaUiState {
                    val meta = ctrl.metadata
                    val pb = ctrl.playbackState
                    val title =
                        meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
                            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                            ?: ""
                    val artist =
                        meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
                            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                            ?: ""
                    val bmp =
                        meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                    val dur = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
                    val pos = pb?.position?.coerceAtLeast(0L) ?: 0L
                    val playing = pb?.state == PlaybackState.STATE_PLAYING
                    return YasMediaUiState(
                        hasMedia = title.isNotBlank() || playing || dur > 0L,
                        title = title,
                        artist = artist,
                        packageName = ctrl.packageName.orEmpty(),
                        isPlaying = playing,
                        positionMs = pos,
                        durationMs = dur,
                        artwork = bmp?.takeIf { !it.isRecycled }?.let { Icon.createWithBitmap(downscaleArtwork(it)) },
                        token = ctrl.sessionToken,
                    )
                }

                fun emitBest() {
                    val current =
                        activeKey?.let { entries[it] }
                            ?: entries.values.firstOrNull { it.isPlaying == true }
                            ?: entries.values.firstOrNull { it.active }
                            ?: entries.values.lastOrNull()
                    if (current != null) {
                        val base = current.toUiState()
                        val ctrl =
                            activeController
                                ?: current.token?.let { runCatching { MediaController(context, it) }.getOrNull() }
                        val pos = ctrl?.playbackState?.position?.coerceAtLeast(0L) ?: 0L
                        val dur =
                            ctrl?.metadata
                                ?.getLong(MediaMetadata.METADATA_KEY_DURATION)
                                ?.coerceAtLeast(0L) ?: 0L
                        trySend(base.copy(positionMs = pos, durationMs = dur))
                        return
                    }
                    val fallbackCtrl = activeController
                    if (fallbackCtrl != null) {
                        val snap = snapshotFromController(fallbackCtrl)
                        if (snap.hasMedia) {
                            trySend(snap)
                            return
                        }
                    }
                    trySend(YasMediaUiState())
                }

                val ctrlCallback =
                    object : MediaController.Callback() {
                        override fun onPlaybackStateChanged(state: PlaybackState?) = emitBest()

                        override fun onMetadataChanged(metadata: MediaMetadata?) = emitBest()
                    }

                fun bindActiveSession(controllers: List<MediaController>?) {
                    val chosen =
                        controllers?.firstOrNull {
                            it.playbackState?.state == PlaybackState.STATE_PLAYING
                        } ?: controllers?.firstOrNull()
                    if (chosen?.sessionToken != activeController?.sessionToken) {
                        runCatching { activeController?.unregisterCallback(ctrlCallback) }
                        activeController = chosen
                        runCatching { chosen?.registerCallback(ctrlCallback, mainHandler) }
                    }
                    emitBest()
                }

                val msm = context.getSystemService(MediaSessionManager::class.java)
                val sessionsListener =
                    MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
                        bindActiveSession(controllers)
                    }

                val listener =
                    object : MediaDataManager.Listener {
                        override fun onMediaDataLoaded(
                            key: String,
                            oldKey: String?,
                            data: MediaData,
                            immediately: Boolean,
                        ) {
                            if (oldKey != null && oldKey != key) {
                                entries.remove(oldKey)
                                if (activeKey == oldKey) activeKey = key
                            }
                            entries.remove(key)
                            entries[key] = data
                            if (activeKey == null || data.isPlaying == true || data.active) {
                                activeKey = key
                            }
                            pruneInactiveEntries()
                            emitBest()
                        }

                        override fun onMediaDataRemoved(key: String, userInitiated: Boolean) {
                            entries.remove(key)
                            if (activeKey == key) {
                                activeKey = entries.keys.lastOrNull()
                            }
                            emitBest()
                        }

                        override fun onCurrentActiveMediaChanged(key: String?, data: MediaData?) {
                            activeKey = key
                            if (key != null && data != null) {
                                entries.remove(key)
                                entries[key] = data
                            }
                            pruneInactiveEntries()
                            emitBest()
                        }
                    }

                mediaDataManager.addListener(listener)
                runCatching {
                    msm?.addOnActiveSessionsChangedListener(sessionsListener, null, mainHandler)
                    bindActiveSession(msm?.getActiveSessions(null))
                }
                emitBest()

                awaitClose {
                    mediaDataManager.removeListener(listener)
                    runCatching { msm?.removeOnActiveSessionsChangedListener(sessionsListener) }
                    runCatching { activeController?.unregisterCallback(ctrlCallback) }
                }
            }
            .distinctUntilChanged()

    fun togglePlayPause(ui: YasMediaUiState) {
        val runnable = ui.playPauseRunnable
        if (runnable != null) {
            runnable.run()
            return
        }
        ui.token?.let { token ->
            runCatching {
                val ctrl = MediaController(context, token)
                if (ui.isPlaying) ctrl.transportControls.pause() else ctrl.transportControls.play()
            }
        }
    }

    fun skipPrevious(ui: YasMediaUiState) {
        val runnable = ui.prevRunnable
        if (runnable != null) {
            runnable.run()
            return
        }
        ui.token?.let { token ->
            runCatching { MediaController(context, token).transportControls.skipToPrevious() }
        }
    }

    fun skipNext(ui: YasMediaUiState) {
        val runnable = ui.nextRunnable
        if (runnable != null) {
            runnable.run()
            return
        }
        ui.token?.let { token ->
            runCatching { MediaController(context, token).transportControls.skipToNext() }
        }
    }

    fun seekTo(ui: YasMediaUiState, posMs: Long) {
        ui.token?.let { token ->
            runCatching {
                MediaController(context, token).transportControls.seekTo(posMs.coerceAtLeast(0L))
            }
        }
    }

    fun openPlayerApp(ui: YasMediaUiState) {
        val intent = ui.clickIntent ?: return
        activityStarter.postStartActivityDismissingKeyguard(intent)
    }

    fun openOutputSwitcher(ui: YasMediaUiState) {
        val userHandle = if (ui.userId >= 0) UserHandle.of(ui.userId) else userTracker.userHandle
        if (ui.packageName.isNotEmpty() && ui.packageName != "INVALID") {
            mediaOutputDialogManager.createAndShow(
                userHandle = userHandle,
                packageName = ui.packageName,
                token = ui.token,
            )
        } else {
            mediaOutputDialogManager.createAndShowForSystemRouting(userHandle = userHandle)
        }
    }

    private fun MediaData.toUiState(): YasMediaUiState {
        val semantic = semanticActions
        return YasMediaUiState(
            hasMedia = true,
            title = song?.toString()?.takeIf { it.isNotBlank() } ?: app.orEmpty(),
            artist = artist?.toString().orEmpty(),
            appName = app.orEmpty(),
            packageName = packageName,
            deviceName = device?.name?.toString().orEmpty(),
            isPlaying = isPlaying == true,
            artwork = artwork,
            token = token,
            clickIntent = clickIntent,
            userId = userId,
            playPauseRunnable = semantic?.playOrPause?.action,
            prevRunnable = semantic?.prevOrCustom?.action,
            nextRunnable = semantic?.nextOrCustom?.action,
        )
    }

    private companion object {
        private const val MAX_ARTWORK_PX = 256
        private const val MAX_INACTIVE_ENTRIES = 3
    }
}
