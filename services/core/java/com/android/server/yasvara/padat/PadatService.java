/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.yasvara.padat;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerExecutor;
import android.os.IBinder;
import android.os.IServiceManager;
import android.os.Process;
import android.os.RemoteException;
import android.os.ResultReceiver;
import android.os.Service;
import android.os.ServiceManager;
import android.os.ShellCallback;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;
import com.android.internal.os.BinderInternal;
import com.android.server.FgThread;
import com.android.server.ServiceThread;
import com.android.server.art.ArtManagerLocal;
import com.android.server.art.model.DexoptResult;
import com.android.server.pm.DexOptHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import yasvara.padat.IPadat;

/**
 * Padat realtime per-app F2FS compression coordinator.
 *
 * <p>Thin Java service in {@code system_server}: delegates all Smart Probe analysis, policy
 * persistence, and atomic F2FS compression work to the lazy native Rust daemon {@code padatd}
 * ({@code yasvara.padat}), and bridges Android 17 lifecycle hooks (APK install staging,
 * {@code ACTION_PACKAGE_ADDED}, ART {@code DexoptDoneCallback}, Pentas game auto-pause,
 * and idle+charging block-release maintenance).
 */
public final class PadatService extends IYasvaraPadat.Stub {
    private static final String TAG = "PadatService";

    public static final String SERVICE_NAME = "yasvara_padat";
    public static final String SHELL_ALIAS = "padat";
    private static final String DAEMON_SERVICE = "yasvara.padat";
    static final String PERMISSION_MANAGE = "yasvara.permission.MANAGE_PADAT";
    private static final String KEY_GAME_FOCUS = "pentas_game_focus";

    static final int SCOPE_APK_LIB = 0x01;
    static final int SCOPE_ART_OAT = 0x02;
    static final int SCOPE_EXT_DATA = 0x04;
    static final int SCOPE_OBB = 0x08;
    static final int SCOPE_INTERNAL = 0x10;
    static final int SCOPE_TIER1 = SCOPE_APK_LIB | SCOPE_ART_OAT;
    static final int SCOPE_FULL = SCOPE_APK_LIB | SCOPE_ART_OAT | SCOPE_EXT_DATA | SCOPE_OBB;

    private static final long MAINT_MIN_INTERVAL_MS = TimeUnit.HOURS.toMillis(6);
    private static final long MAINT_SCREEN_OFF_DELAY_MS = TimeUnit.MINUTES.toMillis(2);
    private static final long POST_SESSION_SYNC_DELAY_MS = TimeUnit.SECONDS.toMillis(90);
    private static final long DAEMON_WAKE_TIMEOUT_MS = 2500L;
    private static final long DAEMON_WAKE_BACKOFF_MS = 3000L;
    private static final long DAEMON_IDLE_RELEASE_MS = 10_000L;
    private static final File POLICY_FILE = new File("/data/system/padat/policy.json");

    private static volatile PadatService sInstance;

    private final Context mContext;
    /** Lightweight shared handler for fast, non-blocking event/observer callbacks only. */
    private final Handler mEventHandler;
    /** Dedicated background worker thread for all blocking padatd IPCs & filesystem scans. */
    private final ServiceThread mWorkerThread;
    private final Handler mWorkerHandler;
    private final HandlerExecutor mWorkerExecutor;
    private final Object mDaemonLock = new Object();
    private IPadat mDaemon;
    private volatile long mLastDaemonWakeFailMs = 0L;
    private final Runnable mReleaseDaemonRunnable = () -> {
        synchronized (mDaemonLock) {
            mDaemon = null;
        }
        Binder.flushPendingCommands();
    };

    private final Object mPolicyLock = new Object();
    private boolean mPolicyLoaded = false;
    private boolean mAutoTier1 = false;
    private final ArrayMap<String, AppPolicyCache> mAppPolicies = new ArrayMap<>();

    private volatile boolean mUserPaused = false;
    private volatile boolean mGamePaused = false;
    private volatile boolean mScreenInteractive = true;
    private volatile boolean mDexoptHooked = false;
    private String mActiveGamePkg = "";
    private volatile String mPendingSessionSyncPkg = "";
    private long mLastMaintElapsedMs = 0L;

    private final Runnable mMaintRunnable = this::runIdleMaintenance;
    private final Runnable mPostSessionSyncRunnable = this::runPostSessionSync;

    private static final int MAX_PARALLEL_APPS = 3;
    private final Object mQueueLock = new Object();
    private final Object mPolicyWriteLock = new Object();
    private final ArrayList<BatchItem> mBatchItems = new ArrayList<>();
    private final ExecutorService mBatchPool;
    private int mActiveBatchWorkers = 0;
    private volatile boolean mBatchRunning = false;
    private volatile boolean mBatchCancelled = false;
    private volatile String mBatchRunningPolicy = "skip";

    private static final class BatchItem {
        final String pkg;
        final String label;
        final String action; // "compress", "sync", "decompress"
        final String runningPolicy; // "skip", "force_stop", "continue"
        final boolean useSavedPolicy;
        final boolean keepAppScopes;
        final String preset;
        final int algo;
        final int level;
        final int clusterKb;
        final int scopeMask;

        volatile String state = "queued"; // queued, running, done, skipped, error, cancelled
        volatile String message = "";
        volatile long savedDeltaBytes = 0L;
        volatile long compressedFiles = 0L;
        volatile long decompressedFiles = 0L;
        volatile long skippedProbe = 0L;

        BatchItem(String pkg, String label, String action, String runningPolicy,
                boolean useSavedPolicy, boolean keepAppScopes, String preset, int algo,
                int level, int clusterKb, int scopeMask) {
            this.pkg = pkg;
            this.label = label;
            this.action = action;
            this.runningPolicy = runningPolicy;
            this.useSavedPolicy = useSavedPolicy;
            this.keepAppScopes = keepAppScopes;
            this.preset = preset;
            this.algo = algo;
            this.level = level;
            this.clusterKb = clusterKb;
            this.scopeMask = scopeMask;
        }
    }

    private static final class AppPolicyCache {
        final String mode; // "off", "fast", "balanced", "max", "custom"
        final int algo;    // 0=lz4, 1=lz4hc, 2=zstd
        final int level;
        final int clusterKb;
        final int scopeMask;

        AppPolicyCache(String mode, int algo, int level, int clusterKb, int scopeMask) {
            this.mode = mode;
            this.algo = algo;
            this.level = level;
            this.clusterKb = clusterKb;
            this.scopeMask = scopeMask;
        }
    }

    public PadatService(@NonNull Context context) {
        mContext = context;
        mEventHandler = BackgroundThread.getHandler();
        mWorkerThread = new ServiceThread("PadatWorker", Process.THREAD_PRIORITY_BACKGROUND,
                /* allowIo= */ true);
        mWorkerThread.start();
        mWorkerHandler = new Handler(mWorkerThread.getLooper());
        mWorkerExecutor = new HandlerExecutor(mWorkerHandler);
        final AtomicInteger batchSeq = new AtomicInteger(1);
        final ThreadPoolExecutor batchPool = new ThreadPoolExecutor(
                MAX_PARALLEL_APPS,
                MAX_PARALLEL_APPS,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    final Thread t = new Thread(() -> {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                        r.run();
                    }, "PadatBatch-" + batchSeq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                });
        batchPool.allowCoreThreadTimeOut(true);
        mBatchPool = batchPool;
        sInstance = this;

        registerReceivers();
        registerGameFocusObserver();
    }

    private void registerReceivers() {
        final IntentFilter bootFilter = new IntentFilter(Intent.ACTION_BOOT_COMPLETED);
        mContext.registerReceiverForAllUsers(new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                mWorkerHandler.post(PadatService.this::onBootCompleted);
            }
        }, bootFilter, null, mEventHandler);

        final IntentFilter pkgFilter = new IntentFilter();
        pkgFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        pkgFilter.addDataScheme("package");
        mContext.registerReceiverForAllUsers(new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                final String act = intent.getAction();
                // On app update Android broadcasts PACKAGE_ADDED (EXTRA_REPLACING=true) followed
                // immediately by PACKAGE_REPLACED. Skip the first to avoid duplicate sync work.
                if (Intent.ACTION_PACKAGE_ADDED.equals(act)
                        && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                    return;
                }
                final Uri data = intent.getData();
                if (data == null) return;
                final String pkg = data.getSchemeSpecificPart();
                if (TextUtils.isEmpty(pkg)) return;
                mWorkerHandler.post(() -> onPackageInstalledOrUpdated(pkg));
            }
        }, pkgFilter, null, mEventHandler);

        // Foreground broadcasts (SCREEN_ON/OFF, 10s ANR timeout) MUST run on a non-blocking
        // handler and never share a Looper with long-running padatd IPCs.
        final IntentFilter screenFilter = new IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_POWER_CONNECTED);
        mContext.registerReceiverForAllUsers(new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                final String act = intent.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(act)) {
                    mScreenInteractive = true;
                    mWorkerHandler.removeCallbacks(mMaintRunnable);
                } else if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                    mScreenInteractive = false;
                    scheduleIdleMaintenanceIfEligible();
                } else if (Intent.ACTION_POWER_CONNECTED.equals(act)) {
                    if (!mScreenInteractive) {
                        scheduleIdleMaintenanceIfEligible();
                    }
                }
            }
        }, screenFilter, null, FgThread.getHandler());
    }

    private void registerGameFocusObserver() {
        try {
            mContext.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(KEY_GAME_FOCUS),
                    false,
                    new ContentObserver(mEventHandler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            updateGameFocusPause();
                        }
                    },
                    UserHandle.USER_ALL);
        } catch (Exception e) {
            Slog.w(TAG, "Failed to observe " + KEY_GAME_FOCUS, e);
        }
    }

    private void updateGameFocusPause() {
        final String focus = Settings.Secure.getStringForUser(
                mContext.getContentResolver(), KEY_GAME_FOCUS, UserHandle.USER_CURRENT);
        final String cleanFocus = focus != null ? focus.trim() : "";
        final boolean inGame = !cleanFocus.isEmpty();

        // Track opted-in game exit so any in-game asset updates / patches downloaded during the
        // session get incrementally released & compressed 90 seconds after exiting the game!
        // Never perform blocking daemon IPCs on BackgroundThread here; defer policy check to
        // PadatWorker when the delayed runnable fires.
        final String prevGame = mActiveGamePkg;
        mActiveGamePkg = cleanFocus;
        if (!prevGame.isEmpty() && !prevGame.equals(cleanFocus)) {
            schedulePostSessionSyncIfOptedIn(prevGame);
        } else if (inGame && cleanFocus.equals(mPendingSessionSyncPkg)) {
            mWorkerHandler.removeCallbacks(mPostSessionSyncRunnable);
            mPendingSessionSyncPkg = "";
        }

        if (inGame == mGamePaused) return;
        mGamePaused = inGame;
        // Only notify if padatd is currently alive — never wake an idle daemon for a game launch.
        // IPadat.setPaused is oneway so this never blocks BackgroundThread.
        final IPadat d = peekDaemon();
        if (d != null) {
            try {
                d.setPaused(mGamePaused || mUserPaused);
            } catch (RemoteException ignored) {
            }
        }
    }

    private void schedulePostSessionSyncIfOptedIn(@NonNull String pkg) {
        final boolean loaded;
        final AppPolicyCache ap;
        synchronized (mPolicyLock) {
            loaded = mPolicyLoaded;
            ap = mAppPolicies.get(pkg);
        }
        if (loaded) {
            if (ap == null || "off".equals(ap.mode)) return;
            // Only needed when data/obb/internal scopes are enabled (in-game patches).
            if ((ap.scopeMask & (SCOPE_EXT_DATA | SCOPE_OBB | SCOPE_INTERNAL)) == 0) return;
        }
        mPendingSessionSyncPkg = pkg;
        mWorkerHandler.removeCallbacks(mPostSessionSyncRunnable);
        mWorkerHandler.postDelayed(mPostSessionSyncRunnable, POST_SESSION_SYNC_DELAY_MS);
    }

    private void runPostSessionSync() {
        final String pkg = mPendingSessionSyncPkg;
        mPendingSessionSyncPkg = "";
        if (TextUtils.isEmpty(pkg) || mGamePaused) return;
        ensurePolicyLoaded();
        final AppPolicyCache ap = getCachedAppPolicy(pkg);
        if (ap == null || "off".equals(ap.mode)) return;
        if ((ap.scopeMask & (SCOPE_EXT_DATA | SCOPE_OBB | SCOPE_INTERNAL)) == 0) return;
        // Heavy ZSTD (e.g. level 15..22) runs only while charging; defer battery sessions to
        // idle+charging maintenance so exiting a game on battery never drains or heats the phone.
        if (ap.algo == 2 && ap.level >= 15) {
            final BatteryManager bm = mContext.getSystemService(BatteryManager.class);
            if (bm == null || !bm.isCharging()) {
                Slog.i(TAG, "Deferring heavy ZSTD:" + ap.level
                        + " post-session sync for " + pkg + " until charging");
                return;
            }
        }
        try {
            final IPadat d = requireDaemon();
            if (d == null) return;
            final String rep = d.syncPackageJson(pkg, ap.algo, ap.level, ap.clusterKb, ap.scopeMask);
            Slog.i(TAG, "Post-session in-game update sync for " + pkg + ": " + rep);
        } catch (Exception e) {
            Slog.w(TAG, "Post-session sync failed for " + pkg + ": " + e.getMessage());
        }
    }

    private void onBootCompleted() {
        hookArtDexoptCallback();
        // Zero boot overhead when Padat has never been configured: only skip waking padatd when
        // `/data/system/padat` is actually traversable AND `policy.json` is absent. Never mark
        // `mPolicyLoaded = true` on EACCES / SELinux denial so hooks don't go permanently blind.
        final File policyDir = POLICY_FILE.getParentFile();
        if (policyDir != null && policyDir.isDirectory() && policyDir.canExecute()
                && !POLICY_FILE.exists()) {
            synchronized (mPolicyLock) {
                mPolicyLoaded = true;
            }
            return;
        }
        ensurePolicyLoaded();
        // Clean up any `.padat.*.tmp` orphaned by a sudden power loss.
        try {
            final IPadat d = requireDaemon();
            if (d != null) {
                final long removed = d.cleanupStaleTemps();
                if (removed > 0) {
                    Slog.i(TAG, "Cleaned up " + removed + " stale Padat temp files");
                }
            }
        } catch (Exception e) {
            Slog.w(TAG, "Boot cleanup skipped: " + e.getMessage());
        }
    }

    private void hookArtDexoptCallback() {
        if (mDexoptHooked) return;
        try {
            final ArtManagerLocal art = DexOptHelper.getArtManagerLocal();
            art.addDexoptDoneCallback(true /* onlyIncludeUpdates */,
                    mWorkerExecutor, this::onDexoptDone);
            mDexoptHooked = true;
            Slog.i(TAG, "Hooked ArtManagerLocal.DexoptDoneCallback for realtime oat/vdex release");
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to hook ArtManagerLocal yet: " + t.getMessage());
        }
    }

    private void onDexoptDone(@NonNull DexoptResult result) {
        ensurePolicyLoaded();
        for (DexoptResult.PackageDexoptResult pkgRes : result.getPackageDexoptResults()) {
            final String pkg = pkgRes.getPackageName();
            if (TextUtils.isEmpty(pkg)) continue;
            handlePackageArtifactsPostDexopt(pkg);
        }
    }

    /**
     * Called from {@code PackageInstallerSession.doWriteInternal} before APK bytes hit disk.
     * Applies per-app directory inheritance on {@code stageDir} for ANY opted-in package (Fast,
     * Balanced, Max, Custom) or when global Auto Tier-1 is enabled, so updated APKs & libs
     * compress in realtime in a single write pass!
     */
    public static void onInstallStage(@Nullable String packageName, @Nullable File stageDir) {
        final PadatService svc = sInstance;
        if (svc == null || TextUtils.isEmpty(packageName) || stageDir == null) return;
        svc.ensurePolicyLoaded();
        final AppPolicyCache ap = svc.getCachedAppPolicy(packageName);
        final int algo;
        final int level;
        final int clusterKb;
        if (ap != null) {
            if ("off".equals(ap.mode) || (ap.scopeMask & SCOPE_APK_LIB) == 0) return;
            // Never stamp heavy ZSTD (> level 3) onto realtime install staging dirs;
            // stage fast with LZ4 16K and let idle+charging maintenance promote to ZSTD.
            if (ap.algo == 2 && ap.level > 3) {
                algo = 0;
                level = 0;
                clusterKb = 16;
            } else {
                algo = ap.algo;
                level = ap.level;
                clusterKb = ap.clusterKb;
            }
        } else if (svc.mAutoTier1) {
            algo = 0;
            level = 0;
            clusterKb = 16;
        } else {
            return;
        }
        try {
            final IPadat d = svc.requireDaemon();
            if (d != null) {
                d.applyDirProfile(stageDir.getAbsolutePath(), algo, level, clusterKb);
            }
        } catch (Exception e) {
            Slog.w(TAG, "onInstallStage(" + packageName + ") failed: " + e.getMessage());
        }
    }

    private void onPackageInstalledOrUpdated(@NonNull String pkg) {
        ensurePolicyLoaded();
        final AppPolicyCache ap = getCachedAppPolicy(pkg);
        final File codeDir = resolveCodeDir(pkg);
        if (codeDir == null) return;

        try {
            final IPadat d = requireDaemon();
            if (d == null) return;

            if (ap != null && "off".equals(ap.mode)) {
                d.decompressPackageJson(pkg, SCOPE_TIER1, true);
                return;
            }
            if (ap != null) {
                // Covers ALL opted-in presets (fast / balanced / max / custom) on APK update!
                // Even if the installer left appPackageName null during staging, incremental sync
                // compresses new Tier-1 files, re-stamps new codeDir/lib/oat dir inheritance,
                // and releases newly written blocks cleanly. For heavy ZSTD (> level 3), use fast
                // LZ4 16K immediately and let idle+charging maintenance promote to target ZSTD.
                final int tier1Scopes = ap.scopeMask & SCOPE_TIER1;
                if (tier1Scopes != 0) {
                    final boolean heavyOffline = ap.algo == 2 && ap.level > 3;
                    final int syncAlgo = heavyOffline ? 0 : ap.algo;
                    final int syncLevel = heavyOffline ? 0 : ap.level;
                    final int syncCluster = heavyOffline ? 16 : ap.clusterKb;
                    final String rep = d.syncPackageJson(
                            pkg, syncAlgo, syncLevel, syncCluster, tier1Scopes);
                    if (rep != null && rep.contains("\"busy\"")) {
                        mWorkerHandler.postDelayed(() -> onPackageInstalledOrUpdated(pkg), 8_000L);
                    }
                }
                return;
            }
            if (mAutoTier1) {
                final String rep = d.syncPackageJson(pkg, 0, 0, 16, SCOPE_TIER1);
                if (rep != null && rep.contains("\"busy\"")) {
                    mWorkerHandler.postDelayed(() -> onPackageInstalledOrUpdated(pkg), 8_000L);
                }
            }
        } catch (Exception e) {
            Slog.w(TAG, "Post-install sync failed for " + pkg + ": " + e.getMessage());
        }
    }

    private void handlePackageArtifactsPostDexopt(@NonNull String pkg) {
        final AppPolicyCache ap = getCachedAppPolicy(pkg);
        final File codeDir = resolveCodeDir(pkg);
        if (codeDir == null) return;
        final File oatDir = new File(codeDir, "oat");
        if (!oatDir.isDirectory()) return;

        try {
            final IPadat d = requireDaemon();
            if (d == null) return;

            if (ap != null && "off".equals(ap.mode)) {
                d.decompressPackageJson(pkg, SCOPE_ART_OAT, true);
                return;
            }
            if (ap != null && (ap.scopeMask & SCOPE_ART_OAT) != 0) {
                final boolean heavyOffline = ap.algo == 2 && ap.level > 3;
                final int syncAlgo = heavyOffline ? 0 : ap.algo;
                final int syncLevel = heavyOffline ? 0 : ap.level;
                final int syncCluster = heavyOffline ? 16 : ap.clusterKb;
                d.applyDirProfile(oatDir.getAbsolutePath(), syncAlgo, syncLevel, syncCluster);
                final String rep = d.syncPackageJson(
                        pkg, syncAlgo, syncLevel, syncCluster, SCOPE_ART_OAT);
                if (rep != null && rep.contains("\"busy\"")) {
                    mWorkerHandler.postDelayed(() -> handlePackageArtifactsPostDexopt(pkg), 8_000L);
                }
                return;
            }
            if (mAutoTier1) {
                d.applyDirProfile(oatDir.getAbsolutePath(), 0, 0, 16);
                final String rep = d.syncPackageJson(pkg, 0, 0, 16, SCOPE_ART_OAT);
                if (rep != null && rep.contains("\"busy\"")) {
                    mWorkerHandler.postDelayed(() -> handlePackageArtifactsPostDexopt(pkg), 8_000L);
                }
            }
        } catch (Exception e) {
            Slog.w(TAG, "Post-dexopt release failed for " + pkg + ": " + e.getMessage());
        }
    }

    private void scheduleIdleMaintenanceIfEligible() {
        final long now = SystemClock.elapsedRealtime();
        if (mLastMaintElapsedMs > 0 && (now - mLastMaintElapsedMs) < MAINT_MIN_INTERVAL_MS) {
            return;
        }
        final BatteryManager bm = mContext.getSystemService(BatteryManager.class);
        if (bm == null || !bm.isCharging()) return;
        mWorkerHandler.removeCallbacks(mMaintRunnable);
        mWorkerHandler.postDelayed(mMaintRunnable, MAINT_SCREEN_OFF_DELAY_MS);
    }

    private void runIdleMaintenance() {
        final BatteryManager bm = mContext.getSystemService(BatteryManager.class);
        if (bm == null || !bm.isCharging() || mGamePaused || mScreenInteractive) return;
        ensurePolicyLoaded();
        try {
            final IPadat d = requireDaemon();
            if (d == null) return;
            d.cleanupStaleTemps();
            // Incrementally sync ALL opted-in packages across ALL their configured scopes
            // (including Android/data, OBB, and internal_files) so in-game asset downloads and
            // WOF auto-reserved patches always reclaim disk space automatically!
            final ArrayMap<String, AppPolicyCache> snapshot;
            synchronized (mPolicyLock) {
                snapshot = new ArrayMap<>(mAppPolicies);
            }
            for (int i = 0; i < snapshot.size(); i++) {
                if (mGamePaused || mScreenInteractive || !bm.isCharging()) {
                    Slog.i(TAG, "Idle maintenance deferred (interactive/unplugged)");
                    return;
                }
                final String pkg = snapshot.keyAt(i);
                final AppPolicyCache ap = snapshot.valueAt(i);
                if (ap == null || "off".equals(ap.mode) || ap.scopeMask == 0) continue;
                d.syncPackageJson(pkg, ap.algo, ap.level, ap.clusterKb, ap.scopeMask);
            }
            if (mGamePaused || mScreenInteractive || !bm.isCharging()) {
                return;
            }
            d.releasePathJson("/data/app");
            if (mGamePaused || mScreenInteractive || !bm.isCharging()) {
                return;
            }
            d.releasePathJson("/data/dalvik-cache");
            mLastMaintElapsedMs = SystemClock.elapsedRealtime();
            Slog.i(TAG, "Idle+charging Padat incremental sync complete ("
                    + snapshot.size() + " opted-in packages)");
        } catch (Exception e) {
            Slog.w(TAG, "Idle maintenance error: " + e.getMessage());
        }
    }

    String syncPackageInternal(@NonNull String pkg) {
        ensurePolicyLoaded();
        final AppPolicyCache ap = getCachedAppPolicy(pkg);
        if (ap == null || "off".equals(ap.mode)) {
            return "{\"error\":\"package_not_opted_in\"}";
        }
        try {
            final IPadat d = requireDaemon();
            return d != null
                    ? d.syncPackageJson(pkg, ap.algo, ap.level, ap.clusterKb, ap.scopeMask)
                    : "{\"error\":\"padatd_unavailable\"}";
        } catch (RemoteException e) {
            return "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    @Nullable
    private File resolveCodeDir(@NonNull String pkg) {
        try {
            final ApplicationInfo ai = mContext.getPackageManager().getApplicationInfo(pkg, 0);
            if (ai == null || TextUtils.isEmpty(ai.sourceDir)) return null;
            final File parent = new File(ai.sourceDir).getParentFile();
            if (parent != null && parent.getAbsolutePath().startsWith("/data/app/")) {
                return parent;
            }
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        return null;
    }

    private void ensurePolicyLoaded() {
        synchronized (mPolicyLock) {
            if (mPolicyLoaded) return;
        }
        try {
            final IPadat d = requireDaemon();
            if (d != null) {
                parseAndCachePolicy(d.getPolicyJson());
            }
        } catch (Exception ignored) {
        }
    }

    private void parseAndCachePolicy(@Nullable String json) {
        if (TextUtils.isEmpty(json)) return;
        try {
            final JSONObject root = new JSONObject(json);
            if (root.has("error")) return;
            final boolean autoTier1 = root.optBoolean("auto_tier1", false);
            final ArrayMap<String, AppPolicyCache> map = new ArrayMap<>();
            JSONObject apps = root.optJSONObject("packages");
            if (apps == null) {
                apps = root.optJSONObject("apps");
            }
            if (apps != null) {
                final Iterator<String> it = apps.keys();
                while (it.hasNext()) {
                    final String pkg = it.next();
                    final JSONObject o = apps.optJSONObject(pkg);
                    if (o == null) continue;
                    final String mode = o.has("preset")
                            ? o.optString("preset", "off")
                            : o.optString("mode", "off");
                    final int algo = algoNameToId(o.optString("algo", "lz4"));
                    final int level = o.optInt("level", 0);
                    final int clusterKb = o.optInt("cluster_kb", 16);
                    int mask = 0;
                    if (o.optBoolean("apk_lib", true)) mask |= SCOPE_APK_LIB;
                    if (o.optBoolean("art_oat", true)) mask |= SCOPE_ART_OAT;
                    if (o.optBoolean("external_data", false)) mask |= SCOPE_EXT_DATA;
                    if (o.optBoolean("obb", false)) mask |= SCOPE_OBB;
                    if (o.optBoolean("internal_files", false)) mask |= SCOPE_INTERNAL;
                    map.put(pkg, new AppPolicyCache(mode, algo, level, clusterKb, mask));
                }
            }
            synchronized (mPolicyLock) {
                mAutoTier1 = autoTier1;
                mAppPolicies.clear();
                mAppPolicies.putAll(map);
                mPolicyLoaded = true;
            }
        } catch (Exception e) {
            Slog.w(TAG, "Failed to parse policy JSON: " + e.getMessage());
        }
    }

    @Nullable
    private AppPolicyCache getCachedAppPolicy(@NonNull String pkg) {
        synchronized (mPolicyLock) {
            return mAppPolicies.get(pkg);
        }
    }

    static int algoNameToId(@Nullable String name) {
        if ("lz4hc".equalsIgnoreCase(name)) return 1;
        if ("zstd".equalsIgnoreCase(name)) return 2;
        return 0;
    }

    static String algoIdToName(int algo) {
        if (algo == 1) return "lz4hc";
        if (algo == 2) return "zstd";
        return "lz4";
    }

    private void scheduleDaemonRelease() {
        mEventHandler.removeCallbacks(mReleaseDaemonRunnable);
        mEventHandler.postDelayed(mReleaseDaemonRunnable, DAEMON_IDLE_RELEASE_MS);
    }

    @Nullable
    IPadat peekDaemon() {
        synchronized (mDaemonLock) {
            if (mDaemon != null && mDaemon.asBinder().isBinderAlive()) {
                scheduleDaemonRelease();
                return mDaemon;
            }
        }
        final IBinder b = ServiceManager.checkService(DAEMON_SERVICE);
        return b != null ? attachDaemon(b) : null;
    }

    /**
     * Triggers lazy startup of {@code padatd} via a single non-blocking {@code getService2} RPC
     * to {@code servicemanager} (handle 0), avoiding {@code ServiceManager.waitForService}'s
     * unbounded blocking loop if the lazy daemon crashes or is unavailable.
     */
    @Nullable
    private static IBinder triggerLazyStart() {
        try {
            final IServiceManager sm = IServiceManager.Stub.asInterface(
                    Binder.allowBlocking(BinderInternal.getContextObject()));
            if (sm == null) return null;
            final Service svc = sm.getService2(DAEMON_SERVICE);
            if (svc == null || svc.getTag() != Service.serviceWithMetadata) return null;
            return Binder.allowBlocking(svc.getServiceWithMetadata().service);
        } catch (Throwable t) {
            Slog.w(TAG, "triggerLazyStart(" + DAEMON_SERVICE + ") failed: " + t.getMessage());
            return null;
        }
    }

    /**
     * Connects to or lazily wakes {@code padatd} with a strict bounded deadline
     * ({@value #DAEMON_WAKE_TIMEOUT_MS}ms). Never calls infinite {@code waitForService}.
     */
    @Nullable
    IPadat requireDaemon() {
        synchronized (mDaemonLock) {
            if (mDaemon != null && mDaemon.asBinder().isBinderAlive()) {
                return mDaemon;
            }
        }
        final IPadat existing = peekDaemon();
        if (existing != null) {
            mLastDaemonWakeFailMs = 0L;
            return existing;
        }
        final long now = SystemClock.uptimeMillis();
        final long lastFail = mLastDaemonWakeFailMs;
        if (lastFail > 0L && now - lastFail < DAEMON_WAKE_BACKOFF_MS) {
            return null;
        }
        IBinder b = triggerLazyStart();
        if (b == null) {
            final long deadline = SystemClock.uptimeMillis() + DAEMON_WAKE_TIMEOUT_MS;
            while (SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(30);
                b = ServiceManager.checkService(DAEMON_SERVICE);
                if (b != null) break;
            }
        }
        if (b == null) {
            mLastDaemonWakeFailMs = SystemClock.uptimeMillis();
            Slog.w(TAG, "padatd unavailable after " + DAEMON_WAKE_TIMEOUT_MS + "ms");
            return null;
        }
        mLastDaemonWakeFailMs = 0L;
        return attachDaemon(b);
    }

    @Nullable
    private IPadat attachDaemon(@NonNull IBinder b) {
        final IPadat proxy = IPadat.Stub.asInterface(b);
        if (proxy == null) return null;
        try {
            b.linkToDeath(() -> {
                synchronized (mDaemonLock) {
                    if (mDaemon == proxy) {
                        mDaemon = null;
                    }
                }
            }, 0);
        } catch (RemoteException e) {
            return null;
        }
        synchronized (mDaemonLock) {
            mDaemon = proxy;
        }
        scheduleDaemonRelease();
        return proxy;
    }

    private void enforceManage() {
        final int uid = Binder.getCallingUid();
        if (uid == Process.ROOT_UID || uid == Process.SYSTEM_UID || uid == Process.SHELL_UID) {
            return;
        }
        mContext.enforceCallingOrSelfPermission(PERMISSION_MANAGE,
                "Caller requires " + PERMISSION_MANAGE);
    }

    @Override
    public String getStatusJson() {
        enforceManage();
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = requireDaemon();
            return d != null ? d.statusJson() : "{\"error\":\"padatd_unavailable\"}";
        } catch (RemoteException e) {
            return "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public String getPolicyJson() {
        enforceManage();
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = requireDaemon();
            if (d == null) return "{\"error\":\"padatd_unavailable\"}";
            final String json = d.getPolicyJson();
            parseAndCachePolicy(json);
            return json;
        } catch (RemoteException e) {
            return "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public int setPolicyJson(String json) {
        enforceManage();
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = requireDaemon();
            if (d == null) return -19; // ENODEV
            final int rc = d.setPolicyJson(json != null ? json : "");
            if (rc == 0) {
                parseAndCachePolicy(json);
            }
            return rc;
        } catch (RemoteException e) {
            return -5;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public String getAllStatsJson() {
        enforceManage();
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = requireDaemon();
            return d != null ? d.allStatsJson() : "[]";
        } catch (RemoteException e) {
            return "[]";
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public String scanPackageJson(String pkg, int algo, int level, int clusterKb, int scopeMask) {
        enforceManage();
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = requireDaemon();
            return d != null
                    ? d.scanPackageJson(pkg != null ? pkg : "", algo, level, clusterKb, scopeMask)
                    : "{\"error\":\"padatd_unavailable\"}";
        } catch (RemoteException e) {
            return "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public String compressPackageJson(String pkg, int algo, int level, int clusterKb,
            int scopeMask, boolean allowRunning) {
        enforceManage();
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = requireDaemon();
            return d != null
                    ? d.compressPackageJson(pkg != null ? pkg : "", algo, level, clusterKb,
                            scopeMask, allowRunning)
                    : "{\"error\":\"padatd_unavailable\"}";
        } catch (RemoteException e) {
            return "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public String decompressPackageJson(String pkg, int scopeMask, boolean allowRunning) {
        enforceManage();
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = requireDaemon();
            return d != null
                    ? d.decompressPackageJson(pkg != null ? pkg : "", scopeMask, allowRunning)
                    : "{\"error\":\"padatd_unavailable\"}";
        } catch (RemoteException e) {
            return "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public String releasePathJson(String path) {
        enforceManage();
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = requireDaemon();
            return d != null
                    ? d.releasePathJson(path != null ? path : "")
                    : "{\"error\":\"padatd_unavailable\"}";
        } catch (RemoteException e) {
            return "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public void forceStopPackage(String pkg) {
        enforceManage();
        if (TextUtils.isEmpty(pkg)) return;
        final long ident = Binder.clearCallingIdentity();
        try {
            final ActivityManager am = mContext.getSystemService(ActivityManager.class);
            if (am != null) {
                am.forceStopPackageAsUser(pkg, UserHandle.USER_CURRENT);
            }
        } catch (Exception e) {
            Slog.w(TAG, "forceStopPackage(" + pkg + ") failed: " + e.getMessage());
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public void setPaused(boolean paused) {
        enforceManage();
        mUserPaused = paused;
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = peekDaemon();
            if (d != null) {
                d.setPaused(mUserPaused || mGamePaused);
            }
        } catch (RemoteException ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public void cancelJob() {
        enforceManage();
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = peekDaemon();
            if (d != null) {
                d.cancelJob();
            }
        } catch (RemoteException ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public int enqueueBatchJson(String batchJson) {
        enforceManage();
        if (TextUtils.isEmpty(batchJson)) return -22; // EINVAL
        final long ident = Binder.clearCallingIdentity();
        try {
            final JSONObject root = new JSONObject(batchJson);
            final String runningPolicy = root.optString("running_policy", "skip");
            final JSONArray arr = root.optJSONArray("items");
            if (arr == null || arr.length() == 0) return 0;

            final ArrayList<BatchItem> incoming = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                final String pkg = o.optString("package", "").trim();
                if (pkg.isEmpty()) continue;
                final String label = o.optString("label", pkg);
                final String action = o.optString("action", "compress");
                final boolean useSaved = o.optBoolean("use_saved_policy", false);
                final boolean keepScopes = o.optBoolean("keep_app_scopes", false);
                final String preset = o.optString("preset", "custom");
                final int algo = o.has("algo_id")
                        ? o.optInt("algo_id", 2)
                        : algoNameToId(o.optString("algo", "zstd"));
                final int level = o.optInt("level", 3);
                final int clusterKb = o.optInt("cluster_kb", 64);
                int mask = o.optInt("scope_mask", -1);
                if (mask < 0) {
                    mask = 0;
                    if (o.optBoolean("apk_lib", true)) mask |= SCOPE_APK_LIB;
                    if (o.optBoolean("art_oat", true)) mask |= SCOPE_ART_OAT;
                    if (o.optBoolean("external_data", false)) mask |= SCOPE_EXT_DATA;
                    if (o.optBoolean("obb", false)) mask |= SCOPE_OBB;
                    if (o.optBoolean("internal_files", false)) mask |= SCOPE_INTERNAL;
                }
                final String itemPolicy = o.optString("running_policy", runningPolicy);
                incoming.add(new BatchItem(pkg, label, action, itemPolicy, useSaved, keepScopes,
                        preset, algo, level, clusterKb, mask));
            }
            if (incoming.isEmpty()) return 0;

            final int totalSize;
            synchronized (mQueueLock) {
                if (!mBatchRunning && mActiveBatchWorkers == 0) {
                    mBatchItems.clear();
                    mBatchCancelled = false;
                }
                mBatchCancelled = false;
                mBatchRunningPolicy = runningPolicy;
                for (BatchItem item : incoming) {
                    boolean dup = false;
                    for (BatchItem ex : mBatchItems) {
                        if (ex.pkg.equals(item.pkg)
                                && ("queued".equals(ex.state) || "running".equals(ex.state))) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) {
                        mBatchItems.add(item);
                    }
                }
                totalSize = mBatchItems.size();
                dispatchBatchLocked();
            }
            return totalSize;
        } catch (Exception e) {
            Slog.w(TAG, "enqueueBatchJson failed: " + e.getMessage());
            return -22;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public String getQueueJson() {
        enforceManage();
        try {
            final JSONObject root = new JSONObject();
            final JSONArray itemsArr = new JSONArray();
            final JSONArray activePkgsArr = new JSONArray();
            int done = 0;
            int skipped = 0;
            int errors = 0;
            int queued = 0;
            int activeCount = 0;
            String firstActivePkg = "";
            String firstActiveLabel = "";
            String firstActiveAction = "";
            int firstActiveIdx = -1;
            final boolean running;
            final String runningPolicy;
            final int total;
            synchronized (mQueueLock) {
                running = mBatchRunning;
                runningPolicy = mBatchRunningPolicy;
                total = mBatchItems.size();
                for (int i = 0; i < mBatchItems.size(); i++) {
                    final BatchItem it = mBatchItems.get(i);
                    final String st = it.state;
                    if ("done".equals(st)) done++;
                    else if ("skipped".equals(st) || "cancelled".equals(st)) skipped++;
                    else if ("error".equals(st)) errors++;
                    else if ("queued".equals(st)) queued++;
                    else if ("running".equals(st)) {
                        activeCount++;
                        activePkgsArr.put(it.pkg);
                        if (firstActivePkg.isEmpty()) {
                            firstActivePkg = it.pkg;
                            firstActiveLabel = it.label;
                            firstActiveAction = it.action;
                            firstActiveIdx = i;
                        }
                    }
                    final JSONObject o = new JSONObject();
                    o.put("package", it.pkg);
                    o.put("label", it.label);
                    o.put("action", it.action);
                    o.put("state", st);
                    o.put("message", it.message != null ? it.message : "");
                    o.put("saved_delta_bytes", it.savedDeltaBytes);
                    o.put("compressed_files", it.compressedFiles);
                    o.put("decompressed_files", it.decompressedFiles);
                    o.put("skipped_probe", it.skippedProbe);
                    itemsArr.put(o);
                }
            }
            root.put("running", running);
            root.put("running_policy", runningPolicy);
            root.put("total", total);
            root.put("done", done);
            root.put("skipped", skipped);
            root.put("errors", errors);
            root.put("queued", queued);
            root.put("active_count", activeCount);
            root.put("max_parallel", MAX_PARALLEL_APPS);
            root.put("current_index", firstActiveIdx);
            root.put("active_package", firstActivePkg);
            root.put("active_label", firstActiveLabel);
            root.put("active_action", firstActiveAction);
            root.put("active_packages", activePkgsArr);
            root.put("items", itemsArr);
            return root.toString();
        } catch (Exception e) {
            return "{\"running\":false,\"total\":0,\"items\":[]}";
        }
    }

    @Override
    public void cancelQueue() {
        enforceManage();
        mBatchCancelled = true;
        synchronized (mQueueLock) {
            for (BatchItem it : mBatchItems) {
                if ("queued".equals(it.state)) {
                    it.state = "cancelled";
                    it.message = "Cancelled";
                }
            }
        }
        final long ident = Binder.clearCallingIdentity();
        try {
            final IPadat d = peekDaemon();
            if (d != null) {
                d.cancelJob();
            }
        } catch (RemoteException ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    @Override
    public void cancelPackage(String pkg) {
        enforceManage();
        if (TextUtils.isEmpty(pkg)) return;
        boolean needDaemonCancel = false;
        synchronized (mQueueLock) {
            for (BatchItem it : mBatchItems) {
                if (pkg.equals(it.pkg)) {
                    if ("queued".equals(it.state)) {
                        it.state = "cancelled";
                        it.message = "Cancelled";
                    } else if ("running".equals(it.state)) {
                        needDaemonCancel = true;
                    }
                }
            }
        }
        if (needDaemonCancel || true) {
            final long ident = Binder.clearCallingIdentity();
            try {
                final IPadat d = peekDaemon();
                if (d != null) {
                    d.cancelPackage(pkg);
                }
            } catch (RemoteException ignored) {
            } finally {
                Binder.restoreCallingIdentity(ident);
            }
        }
    }

    /** Dispatches up to {@value #MAX_PARALLEL_APPS} queued items concurrently on {@code mBatchPool}. */
    private void dispatchBatchLocked() {
        if (mBatchCancelled) return;
        final ActivityManager am = mContext.getSystemService(ActivityManager.class);
        while (mActiveBatchWorkers < MAX_PARALLEL_APPS) {
            BatchItem nextItem = null;
            for (int i = 0; i < mBatchItems.size(); i++) {
                final BatchItem cand = mBatchItems.get(i);
                if ("queued".equals(cand.state)) {
                    nextItem = cand;
                    break;
                }
            }
            if (nextItem == null) break;
            final BatchItem item = nextItem;
            item.state = "running";
            mActiveBatchWorkers++;
            mBatchRunning = true;
            mBatchPool.execute(() -> {
                try {
                    ensurePolicyLoaded();
                    runSingleBatchItem(item, item.runningPolicy, am);
                } catch (Throwable t) {
                    item.state = "error";
                    item.message = String.valueOf(t.getMessage());
                } finally {
                    synchronized (mQueueLock) {
                        mActiveBatchWorkers--;
                        if (mBatchCancelled) {
                            for (BatchItem rem : mBatchItems) {
                                if ("queued".equals(rem.state)) {
                                    rem.state = "cancelled";
                                    rem.message = "Cancelled";
                                }
                            }
                        } else {
                            dispatchBatchLocked();
                        }
                        if (mActiveBatchWorkers == 0) {
                            boolean anyPending = false;
                            for (BatchItem rem : mBatchItems) {
                                if ("queued".equals(rem.state) || "running".equals(rem.state)) {
                                    anyPending = true;
                                    break;
                                }
                            }
                            if (!anyPending) {
                                mBatchRunning = false;
                            }
                        }
                    }
                }
            });
        }
    }

    private void runSingleBatchItem(@NonNull BatchItem item, @NonNull String runningPolicy,
            @Nullable ActivityManager am) {
        final IPadat d = requireDaemon();
        if (d == null) {
            item.state = "error";
            item.message = "padatd_unavailable";
            return;
        }

        final AppPolicyCache saved = getCachedAppPolicy(item.pkg);
        final String effPreset;
        final int effAlgo;
        final int effLevel;
        final int effClusterKb;
        final int effScopeMask;

        if ("decompress".equals(item.action) || "off".equals(item.preset)) {
            effPreset = "off";
            effAlgo = 0;
            effLevel = 0;
            effClusterKb = 16;
            effScopeMask = item.scopeMask != 0
                    ? item.scopeMask
                    : (SCOPE_APK_LIB | SCOPE_ART_OAT | SCOPE_EXT_DATA | SCOPE_OBB | SCOPE_INTERNAL);
        } else if (item.useSavedPolicy) {
            if (saved == null || "off".equals(saved.mode)) {
                item.state = "skipped";
                item.message = "No saved policy";
                return;
            }
            effPreset = saved.mode;
            effAlgo = saved.algo;
            effLevel = saved.level;
            effClusterKb = saved.clusterKb;
            effScopeMask = saved.scopeMask != 0 ? saved.scopeMask : SCOPE_TIER1;
        } else {
            effPreset = item.preset;
            effAlgo = item.algo;
            effLevel = item.level;
            effClusterKb = item.clusterKb;
            effScopeMask = (item.keepAppScopes && saved != null && saved.scopeMask != 0)
                    ? saved.scopeMask
                    : (item.scopeMask != 0 ? item.scopeMask : SCOPE_TIER1);
        }

        final boolean forceStop = "force_stop".equals(runningPolicy);
        final boolean allowRunning = forceStop || "continue".equals(runningPolicy);
        if (forceStop && am != null) {
            try {
                am.forceStopPackageAsUser(item.pkg, UserHandle.USER_CURRENT);
                SystemClock.sleep(250);
            } catch (Exception ignored) {
            }
        }

        final String rawRep;
        try {
            if ("decompress".equals(item.action) || "off".equals(effPreset)) {
                rawRep = d.decompressPackageJson(item.pkg, effScopeMask, allowRunning);
            } else if ("sync".equals(item.action) && item.useSavedPolicy) {
                rawRep = d.compressPackageJson(item.pkg, effAlgo, effLevel, effClusterKb,
                        effScopeMask, allowRunning);
            } else {
                rawRep = d.compressPackageJson(item.pkg, effAlgo, effLevel, effClusterKb,
                        effScopeMask, allowRunning);
            }
        } catch (Exception e) {
            item.state = "error";
            item.message = String.valueOf(e.getMessage());
            return;
        }

        try {
            final JSONObject o = new JSONObject(rawRep);
            if (o.has("error")) {
                item.state = "error";
                item.message = o.optString("error", "error");
                return;
            }
            if (o.optBoolean("cancelled", false)) {
                item.state = "cancelled";
                item.message = "Cancelled";
                return;
            }
            if (o.optBoolean("refused_running", false)) {
                item.state = "skipped";
                item.message = "Skipped (app active)";
                return;
            }
            item.savedDeltaBytes = o.optLong("saved_delta_bytes", 0L);
            item.compressedFiles = o.optLong("compressed_files", 0L);
            item.decompressedFiles = o.optLong("decompressed_files", 0L);
            item.skippedProbe = o.optLong("skipped_probe", 0L);

            // Commit policy.json ONLY after a non-refused, non-cancelled run so disk & policy stay in sync.
            if ("decompress".equals(item.action) || "off".equals(effPreset)) {
                persistPackagePolicyUpdate(d, item.pkg, null);
                item.message = "Decompressed " + item.decompressedFiles + " files";
            } else {
                if (!item.useSavedPolicy) {
                    persistPackagePolicyUpdate(d, item.pkg,
                            new AppPolicyCache(effPreset, effAlgo, effLevel, effClusterKb,
                                    effScopeMask));
                }
                item.message = item.compressedFiles + " compressed · " + item.skippedProbe + " skipped";
            }
            item.state = "done";
        } catch (Exception e) {
            item.state = "error";
            item.message = "parse_error";
        }
    }

    private void persistPackagePolicyUpdate(@NonNull IPadat d, @NonNull String pkg,
            @Nullable AppPolicyCache entry) {
        synchronized (mPolicyWriteLock) {
            try {
                final String curJson = d.getPolicyJson();
                final JSONObject root = TextUtils.isEmpty(curJson)
                        ? new JSONObject() : new JSONObject(curJson);
                JSONObject pkgs = root.optJSONObject("packages");
                if (pkgs == null) {
                    pkgs = new JSONObject();
                    root.put("packages", pkgs);
                }
                if (entry == null || "off".equals(entry.mode)) {
                    pkgs.remove(pkg);
                } else {
                    final JSONObject po = new JSONObject();
                    po.put("preset", entry.mode);
                    po.put("algo", algoIdToName(entry.algo));
                    po.put("level", entry.level);
                    po.put("cluster_kb", entry.clusterKb);
                    po.put("apk_lib", (entry.scopeMask & SCOPE_APK_LIB) != 0);
                    po.put("art_oat", (entry.scopeMask & SCOPE_ART_OAT) != 0);
                    po.put("external_data", (entry.scopeMask & SCOPE_EXT_DATA) != 0);
                    po.put("obb", (entry.scopeMask & SCOPE_OBB) != 0);
                    po.put("internal_files", (entry.scopeMask & SCOPE_INTERNAL) != 0);
                    pkgs.put(pkg, po);
                }
                final String nextJson = root.toString();
                if (d.setPolicyJson(nextJson) == 0) {
                    parseAndCachePolicy(nextJson);
                }
            } catch (Exception e) {
                Slog.w(TAG, "persistPackagePolicyUpdate(" + pkg + ") failed: " + e.getMessage());
            }
        }
    }

    long cleanupStaleTempsInternal() {
        try {
            final IPadat d = requireDaemon();
            return d != null ? d.cleanupStaleTemps() : 0L;
        } catch (RemoteException e) {
            return 0L;
        }
    }

    @Override
    public void onShellCommand(FileDescriptor in, FileDescriptor out, FileDescriptor err,
            String[] args, ShellCallback callback, ResultReceiver resultReceiver) {
        new PadatShellCommand(this).exec(this, in, out, err, args, callback, resultReceiver);
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
        if (!com.android.internal.util.DumpUtils.checkDumpPermission(mContext, TAG, pw)) return;
        final boolean polLoaded;
        final int polCount;
        synchronized (mPolicyLock) {
            polLoaded = mPolicyLoaded;
            polCount = mAppPolicies.size();
        }
        pw.println("PadatService:");
        pw.println("  dexoptHooked=" + mDexoptHooked
                + " policyLoaded=" + polLoaded
                + " cachedPolicies=" + polCount
                + " autoTier1=" + mAutoTier1
                + " userPaused=" + mUserPaused
                + " gamePaused=" + mGamePaused
                + " batchRunning=" + mBatchRunning);
        final IPadat d = peekDaemon();
        pw.println("  daemonAlive=" + (d != null));
        if (d != null) {
            try {
                pw.println("  status=" + d.statusJson());
            } catch (RemoteException ignored) {
            }
        }
    }
}
