/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.preview

import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.BitmapDrawable
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.text.format.DateUtils
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.SurfaceControlViewHost
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.InputTransferToken
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.compositionContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.android.compose.animation.scene.SceneKey
import com.android.compose.animation.scene.SceneTransitionLayout
import com.android.compose.animation.scene.rememberMutableSceneTransitionLayoutState
import com.android.compose.animation.scene.transitions
import com.android.compose.theme.PlatformTheme
import com.android.internal.policy.SystemBarUtils
import com.android.systemui.brightness.ui.compose.BrightnessSliderContainer
import com.android.systemui.brightness.ui.compose.ContainerColors
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.qs.composefragment.viewmodel.QSFragmentComposeViewModel
import com.android.systemui.qs.footer.ui.compose.FooterActions
import com.android.systemui.qs.panels.ui.compose.QuickQuickSettings
import com.android.systemui.qs.panels.ui.compose.TileGrid
import com.android.systemui.qs.ui.composable.QuickSettingsTheme
import com.android.systemui.statusbar.notification.collection.NotificationEntry
import com.android.systemui.statusbar.notification.collection.notifcollection.CommonNotifCollection
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.LocalYasGlassFooterAlpha
import com.android.systemui.yasvara.qs.LocalYasGlassRevealAlpha
import com.android.systemui.yasvara.qs.LocalYasGlassSceneVisible
import com.android.systemui.yasvara.qs.LocalYasGlassSharedTileVisible
import com.android.systemui.yasvara.qs.hyperos4.HyperOs4Tokens
import com.android.systemui.yasvara.qs.hyperos4.YasNotificationShadeHeader
import com.android.systemui.yasvara.skin.RenderWithEditGuard
import com.android.systemui.yasvara.skin.YasQsRenderer
import com.android.systemui.yasvara.skins.coloros.COLOROS_TOKENS
import com.android.systemui.yasvara.theme.YasKacaState
import com.android.systemui.yasvara.theme.YasQsStyles
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Serves `call("preview", {yas_surface: "qs_shade", ...})`: embeds SystemUI's REAL live Quick
 * Settings Engine (`HyperOs4QsRenderer`, `ColorOsQsRenderer`, or AOSP `TileGrid` +
 * `BrightnessSliderContainer` + `FooterActions`) and REAL live Notification Engine into a
 * [SurfaceControlViewHost] for Laras Studio — ZERO fake mockups!
 */
@SysUISingleton
class QsShadePreviewManager
@Inject
constructor(
    @Application private val context: Context,
    @Main private val mainHandler: Handler,
    @Background private val backgroundHandler: Handler,
    private val qsViewModelFactory: QSFragmentComposeViewModel.Factory,
    private val yasQsRenderers: Map<String, @JvmSuppressWildcards Provider<YasQsRenderer>>,
    private val notifCollection: CommonNotifCollection,
) {
    private val active = mutableMapOf<IBinder, QsShadePreviewRenderer>()

    fun preview(request: Bundle): Bundle? {
        if (request.getString(StatusBarPreviewManager.KEY_YAS_SURFACE) != SURFACE_QS_SHADE) {
            return null
        }
        val hostToken = request.getBinder(KEY_HOST_TOKEN) ?: return null
        val renderer =
            QsShadePreviewRenderer(
                context = context,
                mainHandler = mainHandler,
                qsViewModelFactory = qsViewModelFactory,
                yasQsRenderers = yasQsRenderers,
                notifCollection = notifCollection,
                request = request,
            )
        mainHandler.runWithScissors({ renderer.render() }, RENDER_WAIT_MS)
        val surfacePackage =
            renderer.surfacePackage ?: return null.also { mainHandler.post { renderer.destroy() } }
        synchronized(active) { active.put(hostToken, renderer) }?.let { old ->
            mainHandler.post { old.destroy() }
        }
        lateinit var deathRecipient: IBinder.DeathRecipient
        val destroy = {
            synchronized(active) { if (active[hostToken] === renderer) active.remove(hostToken) }
            runCatching { hostToken.unlinkToDeath(deathRecipient, 0) }
            mainHandler.post { renderer.destroy() }
        }
        deathRecipient = IBinder.DeathRecipient { destroy() }
        try {
            hostToken.linkToDeath(deathRecipient, 0)
        } catch (e: RemoteException) {
            destroy()
            return null
        }
        val messenger =
            Messenger(
                Handler(backgroundHandler.looper) { message ->
                    when (message.what) {
                        MESSAGE_YAS_SHADE_MODE -> {
                            val pane = message.data.getString(KEY_SHADE_PANE, PANE_CONTROL_CENTER)
                            mainHandler.post { renderer.setPane(pane) }
                        }
                        else -> destroy()
                    }
                    true
                }
            )
        return Bundle().apply {
            putParcelable(KEY_SURFACE_PACKAGE, surfacePackage)
            putParcelable(KEY_CALLBACK, Message.obtain().also { it.replyTo = messenger })
            putInt(KEY_YAS_PROTOCOL, YAS_PROTOCOL_VERSION)
        }
    }

    companion object {
        const val SURFACE_QS_SHADE = "qs_shade"
        const val PANE_CONTROL_CENTER = "control_center"
        const val PANE_NOTIFICATIONS = "notifications"
        const val KEY_SHADE_PANE = "shade_pane"
        const val MESSAGE_YAS_SHADE_MODE = 0x59410201
        private const val KEY_HOST_TOKEN = "host_token"
        private const val KEY_SURFACE_PACKAGE = "surface_package"
        private const val KEY_CALLBACK = "callback"
        private const val KEY_YAS_PROTOCOL = "yas_protocol"
        private const val YAS_PROTOCOL_VERSION = 1
        private const val RENDER_WAIT_MS = 1200L
    }
}

private class QsPreviewLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateController.savedStateRegistry

    fun start() {
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun destroy() {
        runCatching {
            if (lifecycleRegistry.currentState != Lifecycle.State.DESTROYED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            }
        }
    }
}

private data class LiveNotifRow(
    val key: String,
    val appName: String,
    val title: String,
    val text: String,
    val timeLabel: String,
    val packageName: String,
)

/**
 * Isolated live QS & Notification Shade preview rendered inside SystemUI and embedded in Laras.
 * Uses a dedicated [Recomposer] + [CoroutineExceptionHandler] + safe root container so any failure
 * closes only the preview and can never affect SystemUI.
 */
class QsShadePreviewRenderer(
    private val context: Context,
    private val mainHandler: Handler,
    private val qsViewModelFactory: QSFragmentComposeViewModel.Factory,
    private val yasQsRenderers: Map<String, @JvmSuppressWildcards Provider<YasQsRenderer>>,
    private val notifCollection: CommonNotifCollection,
    private val request: Bundle,
) {
    var surfacePackage: SurfaceControlViewHost.SurfacePackage? = null
        private set

    private val paneFlow =
        MutableStateFlow(
            request.getString(
                QsShadePreviewManager.KEY_SHADE_PANE,
                QsShadePreviewManager.PANE_CONTROL_CENTER,
            )
        )
    private var host: SurfaceControlViewHost? = null
    private var scope: CoroutineScope? = null
    private var lifecycleOwner: QsPreviewLifecycleOwner? = null
    private var viewModel: QSFragmentComposeViewModel? = null
    private var destroyed = false

    fun setPane(pane: String) {
        if (destroyed) return
        paneFlow.value = pane
        viewModel?.let { vm ->
            val isNotifs = pane == QsShadePreviewManager.PANE_NOTIFICATIONS
            vm.isQsExpanded = !isNotifs
            vm.setQsExpansionValue(if (isNotifs) 0f else 1f)
            vm.panelExpansionFraction = 1f
        }
    }

    fun render() {
        try {
            build()
        } catch (e: Exception) {
            Log.e(TAG, "Could not build real QS shade preview", e)
            destroy()
        }
    }

    private fun build() {
        val display =
            context.getSystemService(DisplayManager::class.java)
                .getDisplay(request.getInt(KEY_DISPLAY_ID, Display.DEFAULT_DISPLAY))
                ?: return
        val previewContext =
            ContextThemeWrapper(context.createDisplayContext(display), context.theme)

        val owner = QsPreviewLifecycleOwner().also { it.start() }
        lifecycleOwner = owner

        val uiScope =
            CoroutineScope(
                AndroidUiDispatcher.Main +
                    SupervisorJob() +
                    CoroutineExceptionHandler { _, e -> fail(e) }
            )
        scope = uiScope
        val recomposer = Recomposer(uiScope.coroutineContext)
        uiScope.launch { recomposer.runRecomposeAndApplyChanges() }

        val vm = qsViewModelFactory.create(owner.lifecycleScope)
        viewModel = vm
        val initialNotifs = paneFlow.value == QsShadePreviewManager.PANE_NOTIFICATIONS
        vm.isQsVisible = true
        vm.isPanelExpanded = true
        vm.isSmallScreen = true
        vm.isInSplitShade = false
        vm.isStackScrollerOverscrolling = false
        vm.squishinessFraction = 1f
        vm.panelExpansionFraction = 1f
        vm.isQsExpanded = !initialNotifs
        vm.setQsExpansionValue(if (initialNotifs) 0f else 1f)
        owner.lifecycleScope.launch {
            runCatching { vm.activate() }.onFailure { fail(it) }
        }

        val root = SafeQsPreviewRoot(previewContext, ::fail)
        root.setViewTreeLifecycleOwner(owner)
        root.setViewTreeSavedStateRegistryOwner(owner)
        root.compositionContext = recomposer

        val statusBarPx = SystemBarUtils.getStatusBarHeight(previewContext)
        val composeView =
            ComposeView(previewContext).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                compositionContext = recomposer
                setContent {
                    RealQsShadePreviewContent(
                        viewModel = vm,
                        yasQsRenderers = yasQsRenderers,
                        notifCollection = notifCollection,
                        paneFlow = paneFlow,
                        topStatusBarPx = statusBarPx,
                    )
                }
            }
        root.addView(
            composeView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val realSize = Point().also(display::getRealSize)
        val width = realSize.x.coerceAtLeast(1)
        val height = realSize.y.coerceAtLeast(1)
        val targetW = request.getInt(KEY_VIEW_WIDTH, width).coerceAtLeast(1)
        val targetH = request.getInt(KEY_VIEW_HEIGHT, height).coerceAtLeast(1)
        val scale = minOf(targetW.toFloat() / width, targetH.toFloat() / height)
        root.pivotX = 0f
        root.pivotY = 0f
        root.scaleX = scale
        root.scaleY = scale

        val viewHost =
            SurfaceControlViewHost(
                context,
                display,
                request.getBinder(KEY_HOST_TOKEN)?.let { InputTransferToken(it) },
                TAG,
            )
        host = viewHost
        viewHost.setView(
            root,
            WindowManager.LayoutParams(
                    width,
                    height,
                    WindowManager.LayoutParams.TYPE_APPLICATION,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSPARENT,
                )
                .apply { title = TAG },
        )
        surfacePackage = viewHost.surfacePackage
    }

    private fun fail(e: Throwable) {
        Log.e(TAG, "Real QS shade preview failed; closing it", e)
        mainHandler.post { destroy() }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        surfacePackage?.release()
        surfacePackage = null
        host?.release()
        host = null
        lifecycleOwner?.destroy()
        lifecycleOwner = null
        scope?.cancel()
        scope = null
        viewModel = null
    }

    private companion object {
        const val TAG = "QsShadePreview"
        const val KEY_HOST_TOKEN = "host_token"
        const val KEY_VIEW_WIDTH = "width"
        const val KEY_VIEW_HEIGHT = "height"
        const val KEY_DISPLAY_ID = "display_id"
    }
}

@Composable
private fun RealQsShadePreviewContent(
    viewModel: QSFragmentComposeViewModel,
    yasQsRenderers: Map<String, @JvmSuppressWildcards Provider<YasQsRenderer>>,
    notifCollection: CommonNotifCollection,
    paneFlow: MutableStateFlow<String>,
    topStatusBarPx: Int,
) {
    val qsConfig by YasKacaState.qsConfigFlow.collectAsStateWithLifecycle()
    val pane by paneFlow.collectAsState()
    val isNotifPane = pane == QsShadePreviewManager.PANE_NOTIFICATIONS
    val scrollState = rememberScrollState()
    val notifScrollState = rememberScrollState()
    val isDark = isSystemInDarkTheme()

    // Sync real viewModel expansion whenever pane or style changes
    LaunchedEffect(isNotifPane, qsConfig.style, qsConfig.isSplitSwipeEffective) {
        viewModel.isQsVisible = true
        viewModel.isPanelExpanded = true
        viewModel.panelExpansionFraction = 1f
        viewModel.squishinessFraction = 1f
        viewModel.isQsExpanded = !isNotifPane
        viewModel.setQsExpansionValue(if (isNotifPane) 0f else 1f)
    }

    PlatformTheme(isDarkTheme = isDark) {
        // SurfaceControlViewHost has no Activity, so BackHandler / PredictiveBackHandler
        // (used by ColorOS 16, HyperOS 4, and AOSP STL) would crash without a dispatcher owner.
        // Provide it at the outer preview scope so all custom and stock skins are covered.
        val view = LocalView.current
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val backOwner =
            remember(view, lifecycle) {
                object : OnBackPressedDispatcherOwner {
                    override val lifecycle: Lifecycle = lifecycle
                    override val onBackPressedDispatcher =
                        OnBackPressedDispatcher().apply {
                            view.viewRootImpl?.let {
                                setOnBackInvokedDispatcher(it.onBackInvokedDispatcher)
                            }
                        }
                }
            }

        // Keep LocalYasBlurRegionCollector = null so preview glass cards render with translucent
        // alpha cleanly over Laras's live Kaca-blurred wallpaper without colliding with the real
        // shade window's SurfaceControl BlurRegion host.
        CompositionLocalProvider(
            LocalOnBackPressedDispatcherOwner provides backOwner,
            LocalYasBlurRegionCollector provides null,
            LocalYasGlassSceneVisible provides { true },
            LocalYasGlassSharedTileVisible provides { true },
            LocalYasGlassRevealAlpha provides { 1f },
            LocalYasGlassFooterAlpha provides { 1f },
        ) {
            val customRendererProvider =
                if (qsConfig.isCustomSkinActive) yasQsRenderers[qsConfig.style] else null
            val density = androidx.compose.ui.platform.LocalDensity.current
            val topClearanceDp = with(density) { topStatusBarPx.toDp() } + 62.dp

            Box(
                modifier = Modifier.fillMaxSize().padding(top = topClearanceDp)
            ) {
                if (customRendererProvider != null) {
                    val renderer = remember(qsConfig.style) { customRendererProvider.get() }
                    // Render the ACTUAL SystemUI HyperOS 4 or ColorOS 16 Control Center / Notification Header!
                    // Preview surface is non-focusable, so edit triggers are no-ops here.
                    renderer.RenderWithEditGuard(
                        viewModel = viewModel,
                        qsConfig = qsConfig,
                        scrollState = scrollState,
                        bottomContentPaddingPx = 0,
                        modifier = Modifier.fillMaxSize(),
                        activityStarter = null,
                        onRequestEditMode = {},
                    )
                    if (isNotifPane) {
                        val isCos = qsConfig.style == YasQsStyles.COLOROS
                        if (!qsConfig.isSplitSwipeEffective) {
                            YasNotificationShadeHeader(
                                isColorOs = isCos,
                                modifier = Modifier.align(Alignment.TopStart),
                            )
                        }
                        val headerOffsetDp = if (isCos) 126.dp else 132.dp
                        RealNotificationStream(
                            notifCollection = notifCollection,
                            isDark = isDark,
                            qsStyle = qsConfig.style,
                            scrollState = notifScrollState,
                            modifier = Modifier.fillMaxSize().padding(top = headerOffsetDp),
                        )
                    }
                } else {
                    // REAL Stock AOSP / Material Expressive QS Engine inside a real SceneTransitionLayout ContentScope!
                    val aospQsScene = remember { SceneKey("AospPreviewQS") }
                    val aospNotifScene = remember { SceneKey("AospPreviewNotifs") }
                    val sceneState =
                        rememberMutableSceneTransitionLayoutState(
                            initialScene = if (isNotifPane) aospNotifScene else aospQsScene,
                            transitions = transitions {},
                        )
                    LaunchedEffect(isNotifPane) {
                        val target = if (isNotifPane) aospNotifScene else aospQsScene
                        if (sceneState.currentScene != target) {
                            sceneState.snapTo(target)
                        }
                    }
                    SceneTransitionLayout(
                        state = sceneState,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        scene(aospNotifScene) {
                            Column(
                                modifier =
                                    Modifier.fillMaxSize()
                                        .verticalScroll(notifScrollState)
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                QuickQuickSettings(
                                    viewModel = viewModel.quickQuickSettingsViewModel,
                                    listening = { true },
                                )
                                RealNotificationStreamCards(
                                    notifCollection = notifCollection,
                                    isDark = isDark,
                                )
                            }
                        }
                        scene(aospQsScene) {
                            Column(
                                modifier =
                                    Modifier.fillMaxSize()
                                        .verticalScroll(scrollState)
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                if (viewModel.isBrightnessSliderVisible) {
                                    BrightnessSliderContainer(
                                        viewModel = viewModel.containerViewModel.brightnessSliderViewModel,
                                        containerColors =
                                            ContainerColors(
                                                Color.Transparent,
                                                ContainerColors.defaultContainerColor,
                                            ),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                TileGrid(
                                    viewModel = viewModel.containerViewModel.tileGridViewModel,
                                    modifier = Modifier.fillMaxWidth(),
                                    listening = { true },
                                )
                                QuickSettingsTheme {
                                    FooterActions(viewModel = viewModel.footerActionsViewModel)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RealNotificationStream(
    notifCollection: CommonNotifCollection,
    isDark: Boolean,
    qsStyle: String,
    scrollState: ScrollState,
    modifier: Modifier = Modifier,
) {
    val horizontalMargin =
        when (qsStyle) {
            YasQsStyles.COLOROS -> COLOROS_TOKENS.horizontalMargin
            YasQsStyles.HYPEROS4 -> HyperOs4Tokens.HorizontalMargin
            else -> 16.dp
        }
    val cardCornerRadius =
        when (qsStyle) {
            YasQsStyles.COLOROS -> COLOROS_TOKENS.mediaCornerRadius
            YasQsStyles.HYPEROS4 -> HyperOs4Tokens.UniversalCornerRadius
            else -> 22.dp
        }
    Column(
        modifier =
            modifier
                .verticalScroll(scrollState)
                .padding(horizontal = horizontalMargin, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RealNotificationStreamCards(
            notifCollection = notifCollection,
            isDark = isDark,
            cardCornerRadius = cardCornerRadius,
        )
    }
}

@Composable
private fun RealNotificationStreamCards(
    notifCollection: CommonNotifCollection,
    isDark: Boolean,
    cardCornerRadius: androidx.compose.ui.unit.Dp = 22.dp,
) {
    val context = LocalContext.current
    val pm = remember(context) { context.packageManager }
    var revision by remember { mutableStateOf(0) }

    DisposableEffect(notifCollection) {
        val listener =
            object : NotifCollectionListener {
                override fun onEntryAdded(entry: NotificationEntry) { revision++ }
                override fun onEntryUpdated(entry: NotificationEntry) { revision++ }
                override fun onEntryRemoved(entry: NotificationEntry, reason: Int) { revision++ }
            }
        notifCollection.addCollectionListener(listener)
        onDispose { notifCollection.removeCollectionListener(listener) }
    }

    val liveRows =
        remember(revision) {
            runCatching {
                notifCollection.allNotifs
                    .asSequence()
                    .filter { entry ->
                        val n = entry.sbn?.notification ?: return@filter false
                        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                        val text = n.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                        !title.isNullOrBlank() || !text.isNullOrBlank()
                    }
                    .sortedByDescending { it.sbn.postTime }
                    .take(6)
                    .map { entry ->
                        val sbn = entry.sbn
                        val extras = sbn.notification.extras
                        val appLabel =
                            runCatching {
                                pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
                            }.getOrDefault(sbn.packageName.substringAfterLast('.'))
                        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                        val whenStr =
                            runCatching {
                                DateUtils.getRelativeTimeSpanString(
                                    sbn.postTime,
                                    System.currentTimeMillis(),
                                    DateUtils.MINUTE_IN_MILLIS,
                                    DateUtils.FORMAT_ABBREV_RELATIVE,
                                ).toString()
                            }.getOrDefault("now")
                        LiveNotifRow(
                            key = entry.key,
                            appName = appLabel,
                            title = title.ifBlank { appLabel },
                            text = text,
                            timeLabel = whenStr,
                            packageName = sbn.packageName,
                        )
                    }
                    .toList()
            }.getOrDefault(emptyList())
        }

    val rowsToShow =
        if (liveRows.isNotEmpty()) {
            liveRows
        } else {
            listOf(
                LiveNotifRow(
                    key = "empty_live",
                    appName = "System Notification Engine",
                    title = "No active notifications",
                    text = "Live notifications on your device appear here automatically",
                    timeLabel = "Live",
                    packageName = context.packageName,
                )
            )
        }

    val isGlass = YasKacaState.isGlassSurfaceFlow.collectAsStateWithLifecycle().value
    val cardBg =
        if (isGlass) {
            if (isDark) Color(0x52161A22) else Color(0xA6FFFFFF)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f)
        }
    val cardBorder =
        if (isGlass) Color.White.copy(alpha = if (isDark) 0.16f else 0.40f)
        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    val titleColor = if (isDark || isGlass) Color.White else MaterialTheme.colorScheme.onSurface
    val bodyColor =
        if (isDark || isGlass) Color.White.copy(alpha = 0.76f)
        else MaterialTheme.colorScheme.onSurfaceVariant

    rowsToShow.forEach { row ->
        val appBitmap =
            remember(row.packageName) {
                runCatching {
                    val d = pm.getApplicationIcon(row.packageName)
                    if (d is BitmapDrawable && d.bitmap != null) d.bitmap
                    else d.toBitmap(64, 64)
                }.getOrNull()
            }
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(cardCornerRadius))
                    .background(cardBg)
                    .border(0.8.dp, cardBorder, RoundedCornerShape(cardCornerRadius))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (appBitmap != null) {
                Image(
                    bitmap = appBitmap.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.size(36.dp).clip(CircleShape),
                )
            } else {
                Box(
                    modifier = Modifier.size(36.dp).clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = row.title,
                        color = titleColor,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = row.timeLabel,
                        color = bodyColor.copy(alpha = 0.8f),
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
                if (row.text.isNotBlank()) {
                    Text(
                        text = row.text,
                        color = bodyColor,
                        fontSize = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
    Spacer(Modifier.height(16.dp))
}

private class SafeQsPreviewRoot(
    context: Context,
    private val onFailure: (Throwable) -> Unit,
) : FrameLayout(context) {
    private var failed = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (!failed) {
            try {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            } catch (e: Exception) {
                fail(e)
            }
        }
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            MeasureSpec.getSize(heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (failed) return
        try {
            super.onLayout(changed, left, top, right, bottom)
        } catch (e: Exception) {
            fail(e)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (failed) return
        try {
            super.dispatchDraw(canvas)
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun fail(e: Exception) {
        failed = true
        onFailure(e)
    }
}
