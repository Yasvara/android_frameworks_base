/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.yasvara.lelap;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.ActivityManager;
import android.app.ActivityManagerInternal;
import android.app.ActivityTaskManager;
import android.app.AppGlobals;
import android.app.AppOpsManager;
import android.app.TaskStackListener;
import android.app.UidObserver;
import android.app.role.RoleManager;
import android.appwidget.AppWidgetManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.net.Uri;
import android.nfc.NfcAdapter;
import android.os.Binder;
import android.os.Handler;
import android.os.IDeviceIdleController;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.DeviceConfig;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.AtomicFile;
import android.util.Slog;
import android.util.Xml;

import com.android.internal.annotations.GuardedBy;
import com.android.internal.os.BackgroundThread;
import com.android.modules.utils.TypedXmlPullParser;
import com.android.modules.utils.TypedXmlSerializer;
import com.android.server.LocalServices;
import com.android.server.am.ActivityManagerService;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps chosen apps asleep unless the owner has them open or in Recents, and holds the cuts
 * Laras asks for: disabled components and packages, sync authorities, pinned settings, denied
 * jobs, pushes and sensor listeners. The store is the truth; device state follows it at boot,
 * on package and account changes, and whenever something else moves a pinned value.
 *
 * <p>Rules apply to the primary user.
 */
public final class YasvaraLelapService extends IYasvaraLelap.Stub {
    private static final String TAG = "YasvaraLelap";

    public static final String SERVICE_NAME = "yasvara_lelap";
    static final String PERMISSION_MANAGE = "yasvara.permission.MANAGE_LELAP";

    static final String STRICT = "strict";
    static final String NOBOOT = "noboot";
    static final String NOCHAIN = "nochain";
    static final String PUSH = "push";
    static final String JOB = "job";
    static final String SENSOR = "sensor";
    static final String COMPONENT = "component";
    static final String PACKAGE = "package";
    static final String SYNC = "sync";
    static final String SETTING = "setting";
    private static final List<String> KINDS = Arrays.asList(
            STRICT, NOBOOT, NOCHAIN, PUSH, JOB, SENSOR, COMPONENT, PACKAGE, SYNC, SETTING);
    private static final List<String> APP_KINDS = Arrays.asList(STRICT, NOBOOT, NOCHAIN, PUSH);

    private static final File DIR = new File("/data/system/yasvara");
    private static final File STORE = new File(DIR, "lelap.xml");
    private static final File SENSOR_DENY = new File(DIR, "sensor_deny");
    private static final String SENSOR_GEN_PROP = "sys.yasvara.sensor_deny_gen";
    private static final int USER = UserHandle.USER_SYSTEM;
    private static final int DEFAULTS_VERSION = 1;
    private static final int MAX_RULES = 2048;
    private static final int MAX_VALUE_CHARS = 256;
    private static final long RECONCILE_DELAY_MS = 1500;
    private static final long NFC_SLEEP_GRACE_MS = 5000;
    private static final long NFC_BOOT_SLEEP_DELAY_MS = 15000;
    private static final int RECENTS_MAX = 100;
    private static final String NFC_SLEEP_SETTING = "yasvara_nfc_sleep";
    private static final String NFC_AWAKE_PROP = "persist.sys.yasvara.nfc_awake";
    private static final String STRONGBOX_SETTING = "yasvara_strongbox_enabled";
    private static final String STRONGBOX_PROP = "persist.sys.yasvara.strongbox";
    private static final String ADSERVICES_PKG = "com.android.adservices.api";
    private static final String SE_PACKAGE = "com.android.se";
    private static final String[] NFC_PACKAGES = {"com.android.nfc", SE_PACKAGE};
    private static final String[] SETUP_PACKAGES = {
            "com.google.android.setupwizard", "com.google.android.apps.restore"};
    /** Disabling these leaves no way back into Laras. */
    private static final Set<String> NEVER_CUT = Set.of("android", "com.android.systemui",
            "com.android.settings", "com.android.providers.settings", "com.android.phone",
            "org.yasvara.laras");

    private final Context mContext;
    private final Handler mHandler = BackgroundThread.getHandler();
    private final Object mLock = new Object();
    @GuardedBy("mLock")
    private final ArrayMap<String, ArraySet<String>> mRules = new ArrayMap<>();
    /** What a pinned setting held before the pin, keyed by "namespace:key". */
    @GuardedBy("mLock")
    private final ArrayMap<String, String> mSettingBefore = new ArrayMap<>();
    @GuardedBy("mLock")
    private final ArrayMap<String, ContentObserver> mObservers = new ArrayMap<>();
    @GuardedBy("mLock")
    private int mDefaultsVersion;
    private volatile boolean mBooted;
    private volatile boolean mUnlocked;
    /** Strict packages removed from Recents but deferred from sleep while an FGS or UIJ runs. */
    private final Set<String> mDeferredSleep = ConcurrentHashMap.newKeySet();
    /** UIDs corresponding to {@link #mDeferredSleep} for zero-overhead UidObserver filtering. */
    private final Set<Integer> mDeferredSleepUids = ConcurrentHashMap.newKeySet();

    private final Runnable mReconcile = this::reconcileRecents;
    private final Runnable mSleepNfc = this::sleepNfcIfOff;

    public YasvaraLelapService(Context context) {
        mContext = context;
        for (String kind : KINDS) mRules.put(kind, new ArraySet<>());
        synchronized (mLock) {
            load();
            seedDefaultsLocked();
            publishLocked();
            // Nothing strict was opened in this boot yet.
            for (String pkg : mRules.get(STRICT)) LelapPolicy.sleep(pkg);
        }

        IntentFilter boot = new IntentFilter(Intent.ACTION_LOCKED_BOOT_COMPLETED);
        boot.addAction(Intent.ACTION_BOOT_COMPLETED);
        boot.addAction(AccountManager.LOGIN_ACCOUNTS_CHANGED_ACTION);
        boot.addAction(PowerManager.ACTION_POWER_SAVE_WHITELIST_CHANGED);
        context.registerReceiverAsUser(new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                final String action = intent.getAction();
                if (Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
                    onBoot();
                } else if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
                    // Widgets are readable only once the user is unlocked.
                    mUnlocked = true;
                    pruneMissingStrictPackages();
                    disableSetupAppsIfProvisioned();
                    scheduleReconcile();
                    applySync(rules(SYNC), true);
                } else if (PowerManager.ACTION_POWER_SAVE_WHITELIST_CHANGED.equals(action)) {
                    mHandler.post(() -> pinStrict(false));
                } else {
                    mHandler.post(() -> applySync(rules(SYNC), true));
                }
            }
        }, UserHandle.SYSTEM, boot, null, mHandler);

        IntentFilter pkg = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        pkg.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pkg.addDataScheme("package");
        context.registerReceiverAsUser(new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                final Uri data = intent.getData();
                if (data == null) return;
                final boolean gone = Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction())
                        && !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false);
                onPackageChanged(data.getSchemeSpecificPart(), gone);
            }
        }, UserHandle.SYSTEM, pkg, null, mHandler);
    }

    // Binder

    @Override
    public String[] getRules(String kind) {
        enforce();
        return rules(checkKind(kind)).toArray(new String[0]);
    }

    @Override
    public void setRules(String kind, String[] values) {
        enforce();
        checkKind(kind);
        // A removed app stays in the stored set until the next write. Drop it here so one
        // change does not fail validation for every other app.
        if (APP_KINDS.contains(kind)) values = installedOnly(values);
        final ArraySet<String> next = new ArraySet<>();
        if (values != null) {
            for (String v : values) next.add(validate(kind, v));
        }
        final long token = Binder.clearCallingIdentity();
        try {
            final ArraySet<String> added;
            final ArraySet<String> removed;
            synchronized (mLock) {
                final ArraySet<String> old = mRules.get(kind);
                int total = next.size() - old.size();
                for (ArraySet<String> set : mRules.values()) total += set.size();
                if (total > MAX_RULES) throw new IllegalArgumentException("too many rules");
                added = new ArraySet<>(next);
                added.removeAll(old);
                removed = new ArraySet<>(old);
                removed.removeAll(next);
                if (added.isEmpty() && removed.isEmpty()) return;
                if (SETTING.equals(kind)) rememberSettingsLocked(added);
                mRules.put(kind, next);
                save();
                publishLocked();
            }
            apply(kind, added, removed);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    @Override
    public List<String> getEvents() {
        enforce();
        return LelapPolicy.events();
    }

    @Override
    public void clearEvents() {
        enforce();
        LelapPolicy.clearEvents();
    }

    @Override
    public String[] getAsleep() {
        enforce();
        final ArrayList<String> out = new ArrayList<>();
        for (String pkg : rules(STRICT)) {
            if (LelapPolicy.isAsleep(pkg)) out.add(pkg);
        }
        return out.toArray(new String[0]);
    }

    @Override
    public String[] getWidgetKept() {
        enforce();
        final ArrayList<String> out = new ArrayList<>();
        for (String pkg : rules(STRICT)) {
            if (LelapPolicy.isAsleep(pkg) && LelapPolicy.hasWidget(pkg)) out.add(pkg);
        }
        return out.toArray(new String[0]);
    }

    @Override
    public boolean wakeNfc() {
        if (mContext.checkCallingOrSelfPermission(PERMISSION_MANAGE)
                != PackageManager.PERMISSION_GRANTED
                && mContext.checkCallingOrSelfPermission(
                        android.Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("Requires MANAGE_LELAP or WRITE_SECURE_SETTINGS");
        }
        final long token = Binder.clearCallingIdentity();
        try {
            mHandler.removeCallbacks(mSleepNfc);
            wakeNfcStack();
            NfcAdapter adapter = null;
            for (int i = 0; i < 35; i++) {
                adapter = NfcAdapter.getDefaultAdapter(mContext);
                if (adapter != null) break;
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (adapter == null) {
                Slog.w(TAG, "wakeNfc: NfcAdapter did not appear in time");
                return false;
            }
            return adapter.isEnabled() || adapter.enable();
        } catch (RuntimeException e) {
            Slog.w(TAG, "wakeNfc failed", e);
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void enforce() {
        mContext.enforceCallingOrSelfPermission(PERMISSION_MANAGE, TAG);
    }

    private static String checkKind(String kind) {
        if (!KINDS.contains(kind)) throw new IllegalArgumentException("unknown kind " + kind);
        return kind;
    }

    private ArraySet<String> rules(String kind) {
        synchronized (mLock) {
            return new ArraySet<>(mRules.get(kind));
        }
    }

    private String validate(String kind, String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_VALUE_CHARS
                || value.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("bad value");
        }
        switch (kind) {
            case STRICT:
            case NOBOOT:
            case NOCHAIN: {
                final ApplicationInfo info = appInfo(value);
                if (info == null) throw new IllegalArgumentException("not installed: " + value);
                // Privileged and persistent apps carry the platform: push, telephony, the shell.
                if (info.isPrivilegedApp() || (info.flags & ApplicationInfo.FLAG_PERSISTENT) != 0
                        || UserHandle.getAppId(info.uid) < android.os.Process.FIRST_APPLICATION_UID) {
                    throw new IllegalArgumentException("part of the system: " + value);
                }
                if (holdsCoreRole(value)) {
                    throw new IllegalArgumentException("in use by the system: " + value);
                }
                break;
            }
            case PACKAGE:
                if (NEVER_CUT.contains(value)) throw new IllegalArgumentException("refused");
                break;
            case COMPONENT: {
                final ComponentName cn = ComponentName.unflattenFromString(value);
                if (cn == null || NEVER_CUT.contains(cn.getPackageName())) {
                    throw new IllegalArgumentException("refused: " + value);
                }
                break;
            }
            case JOB:
                if (value.indexOf('/') <= 0 || value.endsWith("/")) {
                    throw new IllegalArgumentException("job rule is package/substring");
                }
                break;
            case SETTING:
                if (parseSetting(value) == null) {
                    throw new IllegalArgumentException("setting rule is namespace:key=value");
                }
                break;
            default:
                break;
        }
        return value;
    }

    private boolean holdsCoreRole(String pkg) {
        final RoleManager roles = mContext.getSystemService(RoleManager.class);
        final long token = Binder.clearCallingIdentity();
        try {
            for (String role : new String[] {RoleManager.ROLE_HOME, RoleManager.ROLE_DIALER,
                    RoleManager.ROLE_SMS}) {
                if (roles.getRoleHoldersAsUser(role, UserHandle.SYSTEM).contains(pkg)) return true;
            }
            final String ime = Settings.Secure.getStringForUser(mContext.getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD, USER);
            return ime != null && ime.startsWith(pkg + "/");
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /** Strict rules whose packages are still installed. */
    private String[] installedOnly(String[] values) {
        if (values == null) return null;
        final ArrayList<String> kept = new ArrayList<>(values.length);
        for (String value : values) {
            if (value != null && appInfo(value) != null) kept.add(value);
        }
        return kept.toArray(new String[0]);
    }

    /** Drops per-app rules for packages that are no longer installed. */
    private void pruneMissingStrictPackages() {
        synchronized (mLock) {
            boolean changed = false;
            for (String kind : APP_KINDS) {
                final ArraySet<String> old = mRules.get(kind);
                if (old.isEmpty()) continue;
                final ArraySet<String> next = new ArraySet<>();
                for (String pkg : old) {
                    if (appInfo(pkg) != null) next.add(pkg);
                }
                if (next.size() != old.size()) {
                    Slog.i(TAG, "Dropping " + (old.size() - next.size()) + " " + kind
                            + " rules for uninstalled packages");
                    mRules.put(kind, next);
                    changed = true;
                }
            }
            if (!changed) return;
            save();
            publishLocked();
        }
    }

    private void forgetStrictPackage(String pkg) {
        synchronized (mLock) {
            boolean changed = false;
            for (String kind : APP_KINDS) {
                final ArraySet<String> old = mRules.get(kind);
                if (!old.contains(pkg)) continue;
                final ArraySet<String> next = new ArraySet<>(old);
                next.remove(pkg);
                Slog.i(TAG, "Dropping " + kind + " rule for uninstalled package " + pkg);
                mRules.put(kind, next);
                changed = true;
            }
            if (!changed) return;
            save();
            publishLocked();
        }
    }

    private ApplicationInfo appInfo(String pkg) {
        final long token = Binder.clearCallingIdentity();
        try {
            return mContext.getPackageManager().getApplicationInfoAsUser(pkg,
                    PackageManager.MATCH_DISABLED_COMPONENTS, USER);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    // Policy snapshot

    @GuardedBy("mLock")
    private void publishLocked() {
        final ArraySet<String> strict = new ArraySet<>(mRules.get(STRICT));
        final ArrayMap<String, Integer> appIds = new ArrayMap<>(strict.size());
        for (String pkg : strict) {
            final ApplicationInfo info = appInfo(pkg);
            if (info != null) appIds.put(pkg, UserHandle.getAppId(info.uid));
        }
        final ArraySet<String> jobs = mRules.get(JOB);
        final String[][] jobRules = new String[jobs.size()][];
        for (int i = 0; i < jobRules.length; i++) {
            final String rule = jobs.valueAt(i);
            final int slash = rule.indexOf('/');
            jobRules[i] = new String[] {rule.substring(0, slash), rule.substring(slash + 1)};
        }
        LelapPolicy.set(new LelapPolicy(appIds, strict,
                new ArraySet<>(mRules.get(NOBOOT)), new ArraySet<>(mRules.get(NOCHAIN)),
                new ArraySet<>(mRules.get(PUSH)), jobRules));
    }

    // Applying rules

    private void apply(String kind, ArraySet<String> added, ArraySet<String> removed) {
        switch (kind) {
            case STRICT:
                for (String pkg : removed) releaseStrict(pkg);
                pinStrict(true);
                mHandler.post(mReconcile);
                break;
            case SENSOR:
                writeSensorDeny();
                break;
            case COMPONENT:
                for (String v : removed) setComponent(v, false);
                for (String v : added) setComponent(v, true);
                break;
            case PACKAGE:
                for (String v : removed) setPackage(v, false);
                for (String v : added) setPackage(v, true);
                break;
            case SYNC:
                applySync(removed, false);
                applySync(added, true);
                break;
            case SETTING:
                for (String v : removed) releaseSetting(v);
                for (String v : added) holdSetting(v);
                break;
            default:
                break;
        }
    }

    private void onBoot() {
        mBooted = true;
        LelapPolicy.setWidgetWindowListener(pkg -> mHandler.postDelayed(
                () -> endWidgetWindow(pkg), LelapPolicy.WIDGET_WINDOW_MS + 500));
        LelapPolicy.setWakeListener(pkg -> mHandler.post(() -> onPackageWoken(pkg)));
        LelapPolicy.setUijEndedListener(pkg -> {
            if (mDeferredSleep.contains(pkg)) {
                scheduleReconcile();
            }
        });
        writeSensorDeny();
        for (String v : rules(COMPONENT)) setComponent(v, true);
        for (String v : rules(PACKAGE)) setPackage(v, true);
        for (String v : rules(SETTING)) holdSetting(v);
        pinStrict(true);
        for (String pkg : rules(STRICT)) LelapPolicy.setProviders(pkg, providerComponents(pkg));
        mContext.getSystemService(AppOpsManager.class).startWatchingMode(
                AppOpsManager.OP_RUN_ANY_IN_BACKGROUND, null,
                new AppOpsManager.OnOpChangedInternalListener() {
                    @Override
                    public void onOpChanged(int op, String packageName) {
                        if (LelapPolicy.isStrict(packageName) && LelapPolicy.isAsleep(packageName)) {
                            mHandler.post(() -> pinStrict(false));
                        }
                    }
                });
        try {
            ActivityTaskManager.getService().registerTaskStackListener(new TaskStackListener() {
                @Override
                public void onRecentTaskListUpdated() {
                    scheduleReconcile();
                }

                @Override
                public void onTaskRemoved(int taskId) {
                    scheduleReconcile();
                }
            });
        } catch (RemoteException e) {
            throw e.rethrowFromSystemServer();
        }
        try {
            ActivityManager.getService().registerUidObserver(new UidObserver() {
                @Override
                public void onUidStateChanged(int uid, int procState, long procStateSeq,
                        int capability) {
                    if (mDeferredSleepUids.isEmpty()
                            || procState <= ActivityManager.PROCESS_STATE_FOREGROUND_SERVICE) {
                        return;
                    }
                    if (mDeferredSleepUids.contains(uid)) {
                        scheduleReconcile();
                    }
                }

                @Override
                public void onUidGone(int uid, boolean disabled) {
                    if (!mDeferredSleepUids.isEmpty() && mDeferredSleepUids.contains(uid)) {
                        scheduleReconcile();
                    }
                }
            }, ActivityManager.UID_OBSERVER_PROCSTATE | ActivityManager.UID_OBSERVER_GONE,
                    ActivityManager.PROCESS_STATE_FOREGROUND_SERVICE, mContext.getOpPackageName());
        } catch (RemoteException e) {
            throw e.rethrowFromSystemServer();
        }
        initStrongBoxControl();
        initNfcSleep();
        disableSetupAppsIfProvisioned();
        scheduleReconcile();
    }

    private boolean isStrongBoxEnabled() {
        return Settings.Global.getInt(mContext.getContentResolver(), STRONGBOX_SETTING, 0) != 0;
    }

    private void syncStrongBoxProperty() {
        final boolean enabled = isStrongBoxEnabled();
        final String target = enabled ? "1" : "0";
        try {
            if (!target.equals(SystemProperties.get(STRONGBOX_PROP, ""))) {
                SystemProperties.set(STRONGBOX_PROP, target);
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Cannot set " + STRONGBOX_PROP, e);
        }
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(
                "/sys/kernel/yasvara_hide/hide_strongbox_vintf")) {
            fos.write(enabled ? '0' : '1');
        } catch (java.io.IOException e) {
            Slog.w(TAG, "Cannot sync hide_strongbox_vintf", e);
        }
        if (enabled) {
            // StrongBox SN220T uses OMAPI eSE1 (com.android.se + vendor.secure_element).
            try {
                final PackageManager pm = mContext.getPackageManager();
                final int state = pm.getApplicationEnabledSetting(SE_PACKAGE);
                if (state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                        && state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                    pm.setApplicationEnabledSetting(SE_PACKAGE,
                            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, 0);
                }
            } catch (RuntimeException ignored) {
                // Package not present on this build.
            }
        }
    }

    private void initStrongBoxControl() {
        syncStrongBoxProperty();
        mContext.getContentResolver().registerContentObserver(
                Settings.Global.getUriFor(STRONGBOX_SETTING), false,
                new ContentObserver(mHandler) {
                    @Override
                    public void onChange(boolean selfChange) {
                        syncStrongBoxProperty();
                    }
                }, UserHandle.USER_ALL);
    }

    private void initNfcSleep() {
        if (!mContext.getPackageManager().hasSystemFeature(PackageManager.FEATURE_NFC)) return;
        final IntentFilter nfcFilter = new IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED);
        mContext.registerReceiverAsUser(new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                final int st = intent.getIntExtra(NfcAdapter.EXTRA_ADAPTER_STATE,
                        NfcAdapter.STATE_OFF);
                if (st == NfcAdapter.STATE_OFF) {
                    scheduleNfcSleep(NFC_SLEEP_GRACE_MS);
                } else if (st == NfcAdapter.STATE_ON || st == NfcAdapter.STATE_TURNING_ON) {
                    mHandler.removeCallbacks(mSleepNfc);
                }
            }
        }, UserHandle.SYSTEM, nfcFilter, null, mHandler);

        mContext.getContentResolver().registerContentObserver(
                Settings.Global.getUriFor(NFC_SLEEP_SETTING), false,
                new ContentObserver(mHandler) {
                    @Override
                    public void onChange(boolean selfChange) {
                        if (isNfcSleepEnabled()) {
                            scheduleNfcSleep(1000);
                        } else {
                            mHandler.removeCallbacks(mSleepNfc);
                            wakeNfcStack();
                        }
                    }
                }, UserHandle.USER_ALL);

        if (isNfcSleepEnabled()) {
            scheduleNfcSleep(NFC_BOOT_SLEEP_DELAY_MS);
        } else {
            wakeNfcStack();
        }
    }

    private boolean isNfcSleepEnabled() {
        return Settings.Global.getInt(mContext.getContentResolver(), NFC_SLEEP_SETTING, 1) != 0;
    }

    private void scheduleNfcSleep(long delayMs) {
        mHandler.removeCallbacks(mSleepNfc);
        if (isNfcSleepEnabled()) {
            mHandler.postDelayed(mSleepNfc, delayMs);
        }
    }

    private void wakeNfcStack() {
        try {
            if (!"1".equals(SystemProperties.get(NFC_AWAKE_PROP, ""))) {
                SystemProperties.set(NFC_AWAKE_PROP, "1");
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Cannot set " + NFC_AWAKE_PROP, e);
        }
        final PackageManager pm = mContext.getPackageManager();
        final ActivityManagerService ams = getAms();
        for (String pkg : NFC_PACKAGES) {
            try {
                final int state = pm.getApplicationEnabledSetting(pkg);
                if (state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                        && state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                    pm.setApplicationEnabledSetting(pkg,
                            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, 0);
                }
                if (ams != null) {
                    ams.startPersistentPackage(pkg);
                }
            } catch (RuntimeException ignored) {
                // Package not present on this build.
            }
        }
    }

    private void sleepNfcIfOff() {
        if (!isNfcSleepEnabled()) return;
        try {
            final NfcAdapter adapter = NfcAdapter.getDefaultAdapter(mContext);
            if (adapter != null && adapter.isEnabled()) {
                if (!"1".equals(SystemProperties.get(NFC_AWAKE_PROP, ""))) {
                    SystemProperties.set(NFC_AWAKE_PROP, "1");
                }
                return;
            }
        } catch (RuntimeException ignored) {
            // Adapter already asleep or unavailable.
        }
        final PackageManager pm = mContext.getPackageManager();
        final ActivityManagerService ams = getAms();
        final boolean keepSe = isStrongBoxEnabled();
        for (String pkg : NFC_PACKAGES) {
            if (keepSe && SE_PACKAGE.equals(pkg)) continue;
            try {
                final int state = pm.getApplicationEnabledSetting(pkg);
                if (state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER) {
                    pm.setApplicationEnabledSetting(pkg,
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0);
                }
                if (ams != null) {
                    ams.stopDisabledPersistentPackage(pkg, USER);
                }
            } catch (RuntimeException ignored) {
                // Package not present on this build.
            }
        }
        try {
            if (!"0".equals(SystemProperties.get(NFC_AWAKE_PROP, ""))) {
                SystemProperties.set(NFC_AWAKE_PROP, "0");
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Cannot clear " + NFC_AWAKE_PROP, e);
        }
    }

    private static ActivityManagerService getAms() {
        final Object svc = ServiceManager.getService(Context.ACTIVITY_SERVICE);
        return (svc instanceof ActivityManagerService) ? (ActivityManagerService) svc : null;
    }

    private void disableSetupAppsIfProvisioned() {
        final ContentResolver cr = mContext.getContentResolver();
        final boolean provisioned = Settings.Global.getInt(cr,
                Settings.Global.DEVICE_PROVISIONED, 0) != 0;
        final boolean setupComplete = Settings.Secure.getIntForUser(cr,
                Settings.Secure.USER_SETUP_COMPLETE, 0, USER) != 0;
        if (!provisioned || !setupComplete) return;
        final PackageManager pm = mContext.getPackageManager();
        for (String pkg : SETUP_PACKAGES) {
            try {
                final int state = pm.getApplicationEnabledSetting(pkg);
                if (state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                        && state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    pm.setApplicationEnabledSetting(pkg,
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0);
                    Slog.i(TAG, "Auto-disabled post-setup package: " + pkg);
                }
            } catch (RuntimeException ignored) {
                // Package not installed.
            }
        }
    }

    private void onPackageChanged(String pkg, boolean removed) {
        if (removed) {
            forgetStrictPackage(pkg);
            return;
        }
        synchronized (mLock) {
            if (mRules.get(STRICT).contains(pkg)) publishLocked();
        }
        if (!mBooted) return;
        for (String v : rules(COMPONENT)) {
            if (v.startsWith(pkg + "/")) setComponent(v, true);
        }
        if (LelapPolicy.isStrict(pkg)) {
            pinStrict(false);
            LelapPolicy.setProviders(pkg, providerComponents(pkg));
        }
    }

    // Strict apps

    /** Restricts sleeping strict packages and takes strict packages off the Doze allowlist. */
    private void pinStrict(boolean quiet) {
        if (!mBooted) return;
        final AppOpsManager appOps = mContext.getSystemService(AppOpsManager.class);
        final IDeviceIdleController idle = IDeviceIdleController.Stub.asInterface(
                ServiceManager.getService(Context.DEVICE_IDLE_CONTROLLER));
        List<String> allowlisted = List.of();
        try {
            allowlisted = Arrays.asList(idle.getUserPowerWhitelist());
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Doze allowlist unreadable", e);
        }
        for (String pkg : rules(STRICT)) {
            final ApplicationInfo info = appInfo(pkg);
            if (info == null) continue;
            if (LelapPolicy.isAsleep(pkg)
                    && appOps.unsafeCheckOpRawNoThrow(AppOpsManager.OP_RUN_ANY_IN_BACKGROUND,
                            info.uid, pkg) != AppOpsManager.MODE_IGNORED) {
                appOps.setMode(AppOpsManager.OP_RUN_ANY_IN_BACKGROUND, info.uid, pkg,
                        AppOpsManager.MODE_IGNORED);
                if (!quiet) LelapPolicy.note("pin", pkg, "background use was re-allowed");
            }
            if (allowlisted.contains(pkg)) {
                try {
                    idle.removePowerSaveWhitelistApp(pkg);
                    if (!quiet) LelapPolicy.note("pin", pkg, "was put on the Doze allowlist");
                } catch (RemoteException | RuntimeException e) {
                    Slog.w(TAG, "Cannot take " + pkg + " off the Doze allowlist", e);
                }
            }
        }
    }

    /** Idempotently aligns OP_RUN_ANY_IN_BACKGROUND with the package's current sleep state. */
    private void syncBackgroundOp(String pkg, int uid) {
        if (!mBooted || pkg == null || !LelapPolicy.isStrict(pkg)) return;
        final int desired = LelapPolicy.isAsleep(pkg)
                ? AppOpsManager.MODE_IGNORED : AppOpsManager.MODE_ALLOWED;
        final AppOpsManager appOps = mContext.getSystemService(AppOpsManager.class);
        if (appOps.unsafeCheckOpRawNoThrow(AppOpsManager.OP_RUN_ANY_IN_BACKGROUND, uid, pkg)
                != desired) {
            appOps.setMode(AppOpsManager.OP_RUN_ANY_IN_BACKGROUND, uid, pkg, desired);
        }
    }

    private void onPackageWoken(String pkg) {
        mDeferredSleep.remove(pkg);
        final ApplicationInfo info = appInfo(pkg);
        if (info == null) return;
        mDeferredSleepUids.remove(info.uid);
        syncBackgroundOp(pkg, info.uid);
    }

    private void releaseStrict(String pkg) {
        mDeferredSleep.remove(pkg);
        final ApplicationInfo info = appInfo(pkg);
        if (info == null) return;
        mDeferredSleepUids.remove(info.uid);
        mContext.getSystemService(AppOpsManager.class).setMode(
                AppOpsManager.OP_RUN_ANY_IN_BACKGROUND, info.uid, pkg, AppOpsManager.MODE_ALLOWED);
    }

    private void scheduleReconcile() {
        mHandler.removeCallbacks(mReconcile);
        mHandler.postDelayed(mReconcile, RECONCILE_DELAY_MS);
    }

    /** Stops strict packages that are neither in Recents nor in front. */
    private void reconcileRecents() {
        if (!mBooted) return;
        final ArraySet<String> strict = rules(STRICT);
        if (strict.isEmpty()) {
            mDeferredSleep.clear();
            mDeferredSleepUids.clear();
            return;
        }
        final ArraySet<String> recent = new ArraySet<>();
        try {
            for (ActivityManager.RecentTaskInfo task : ActivityTaskManager.getService()
                    .getRecentTasks(RECENTS_MAX, ActivityManager.RECENT_WITH_EXCLUDED, USER)
                    .getList()) {
                addPackage(recent, task.baseIntent.getComponent());
                addPackage(recent, task.realActivity);
                addPackage(recent, task.baseActivity);
                addPackage(recent, task.topActivity);
            }
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Recents unreadable, leaving strict apps alone", e);
            return;
        }
        final ActivityManagerInternal am = LocalServices.getService(ActivityManagerInternal.class);
        boolean needGraceRetry = false;
        for (String pkg : strict) {
            final ApplicationInfo info = appInfo(pkg);
            if (info == null) continue;
            final Set<String> widget = widgetComponents(pkg);
            LelapPolicy.setWidgetComponents(pkg, widget);
            if (LelapPolicy.isAsleep(pkg)
                    && am.getUidProcessState(info.uid) <= ActivityManager.PROCESS_STATE_TOP) {
                // Opened while a widget window had its process alive.
                LelapPolicy.wake(pkg);
            }
            if (LelapPolicy.isAsleep(pkg)) {
                mDeferredSleep.remove(pkg);
                mDeferredSleepUids.remove(info.uid);
                syncBackgroundOp(pkg, info.uid);
                // A widget placed after the app went to sleep, or one that was removed.
                final boolean stopped = (info.flags & ApplicationInfo.FLAG_STOPPED) != 0;
                if (widget != null && stopped) {
                    setStopped(pkg, false);
                } else if (widget == null && !stopped && mUnlocked
                        && am.getUidProcessState(info.uid)
                                > ActivityManager.PROCESS_STATE_FOREGROUND_SERVICE) {
                    stop(pkg);
                }
                continue;
            }
            if (recent.contains(pkg)) {
                mDeferredSleep.remove(pkg);
                mDeferredSleepUids.remove(info.uid);
                syncBackgroundOp(pkg, info.uid);
                continue;
            }
            // Protect freshly launched apps before their task lands in Recents.
            if (LelapPolicy.inWakeGrace(pkg)) {
                syncBackgroundOp(pkg, info.uid);
                needGraceRetry = true;
                continue;
            }
            // An FGS (music, call) or User-Initiated Job (Drive upload, Share Sheet) outlives
            // its task; defer sleep until it completes and catch completion via UidObserver/UIJ.
            if (am.getUidProcessState(info.uid)
                    <= ActivityManager.PROCESS_STATE_FOREGROUND_SERVICE
                    || LelapPolicy.hasActiveUij(pkg)) {
                mDeferredSleep.add(pkg);
                mDeferredSleepUids.add(info.uid);
                syncBackgroundOp(pkg, info.uid);
                continue;
            }
            mDeferredSleep.remove(pkg);
            mDeferredSleepUids.remove(info.uid);
            LelapPolicy.sleep(pkg);
            syncBackgroundOp(pkg, info.uid);
            if (widget != null) {
                kill(info.uid);
            } else {
                stop(pkg);
            }
        }
        if (mUnlocked) LelapPolicy.setWidgetsKnown();
        if (needGraceRetry) {
            mHandler.removeCallbacks(mReconcile);
            mHandler.postDelayed(mReconcile, LelapPolicy.WAKE_GRACE_MS);
        }
    }

    private void stop(String pkg) {
        try {
            ActivityManager.getService().forceStopPackage(pkg, USER);
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Cannot stop " + pkg, e);
        }
    }

    /** Ends the processes and leaves the stopped flag alone, which keeps a widget drawn. */
    private void kill(int uid) {
        try {
            ActivityManager.getService().killUid(UserHandle.getAppId(uid), USER, "lelap");
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Cannot kill uid " + uid, e);
        }
    }

    private void setStopped(String pkg, boolean stopped) {
        try {
            AppGlobals.getPackageManager().setPackageStoppedState(pkg, stopped, USER);
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Cannot change stopped state of " + pkg, e);
        }
    }

    private void endWidgetWindow(String pkg) {
        if (!LelapPolicy.isAsleep(pkg) || LelapPolicy.inWidgetWindow(pkg)) return;
        final ApplicationInfo info = appInfo(pkg);
        if (info == null) return;
        if (LocalServices.getService(ActivityManagerInternal.class).getUidProcessState(info.uid)
                <= ActivityManager.PROCESS_STATE_FOREGROUND_SERVICE) {
            return;
        }
        kill(info.uid);
    }

    /**
     * The receivers and services that draw this package's widgets, as "{package/class}", or null
     * when none of its widgets is on a host.
     */
    private Set<String> widgetComponents(String pkg) {
        if (!mUnlocked) return null;
        try {
            if (!mContext.getSystemService(AppWidgetManager.class).isBoundWidgetPackage(pkg,
                    USER)) {
                return null;
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Widgets of " + pkg + " unreadable", e);
            return null;
        }
        return providerComponents(pkg);
    }

    /** Every receiver and service of the package that can draw a widget, bound or not. */
    private Set<String> providerComponents(String pkg) {
        final ArraySet<String> out = new ArraySet<>();
        final int flags = PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS
                | PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
        try {
            final PackageManager pm = mContext.getPackageManager();
            final Intent update = new Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                    .setPackage(pkg);
            for (ResolveInfo ri : pm.queryBroadcastReceiversAsUser(update, flags, USER)) {
                out.add(ri.activityInfo.getComponentName().toShortString());
            }
            final ServiceInfo[] services = pm.getPackageInfoAsUser(pkg,
                    PackageManager.GET_SERVICES | flags, USER).services;
            if (services != null) {
                for (ServiceInfo si : services) {
                    if (android.Manifest.permission.BIND_REMOTEVIEWS.equals(si.permission)) {
                        out.add(si.getComponentName().toShortString());
                    }
                }
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Slog.w(TAG, "Widgets of " + pkg + " unreadable", e);
            return null;
        }
        return out;
    }

    private static void addPackage(ArraySet<String> out, ComponentName cn) {
        if (cn != null) out.add(cn.getPackageName());
    }

    // Components and packages

    private void setComponent(String flat, boolean cut) {
        final ComponentName cn = ComponentName.unflattenFromString(flat);
        if (cn == null) return;
        try {
            mContext.getPackageManager().setComponentEnabledSetting(cn,
                    cut ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                    PackageManager.DONT_KILL_APP);
        } catch (RuntimeException e) {
            // Not in this version of the package; the rule waits for one that has it.
            Slog.i(TAG, "No component " + flat);
        }
    }

    private void setPackage(String pkg, boolean cut) {
        try {
            mContext.getPackageManager().setApplicationEnabledSetting(pkg,
                    cut ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                            : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, 0);
        } catch (RuntimeException e) {
            Slog.i(TAG, "No package " + pkg);
        }
        if (ADSERVICES_PKG.equals(pkg)) {
            try {
                DeviceConfig.setProperty("adservices", "global_kill_switch",
                        cut ? "true" : "false", false);
            } catch (RuntimeException e) {
                Slog.w(TAG, "Cannot update adservices global_kill_switch", e);
            }
        }
    }

    // Sync

    private void applySync(Set<String> authorities, boolean cut) {
        if (authorities.isEmpty() || !mBooted) return;
        final Account[] accounts;
        try {
            accounts = AccountManager.get(mContext).getAccountsAsUser(USER);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Accounts unreadable", e);
            return;
        }
        for (Account account : accounts) {
            for (String authority : authorities) {
                try {
                    if (ContentResolver.getIsSyncableAsUser(account, authority, USER) <= 0) {
                        continue;
                    }
                    if (ContentResolver.getSyncAutomaticallyAsUser(account, authority, USER)
                            == cut) {
                        ContentResolver.setSyncAutomaticallyAsUser(account, authority, !cut,
                                USER);
                    }
                } catch (RuntimeException e) {
                    Slog.w(TAG, "Cannot change sync of " + authority, e);
                }
            }
        }
    }

    // Settings

    /** {namespace, key, value}, or null. The key may itself hold colons. */
    private static String[] parseSetting(String rule) {
        final int colon = rule.indexOf(':');
        final int equals = rule.lastIndexOf('=');
        if (colon <= 0 || equals <= colon + 1) return null;
        final String ns = rule.substring(0, colon);
        if (!ns.equals("global") && !ns.equals("secure") && !ns.equals("system")) return null;
        return new String[] {ns, rule.substring(colon + 1, equals), rule.substring(equals + 1)};
    }

    private String readSetting(String ns, String key) {
        final ContentResolver cr = mContext.getContentResolver();
        switch (ns) {
            case "global": return Settings.Global.getString(cr, key);
            case "secure": return Settings.Secure.getStringForUser(cr, key, USER);
            default: return Settings.System.getStringForUser(cr, key, USER);
        }
    }

    private void writeSetting(String ns, String key, String value) {
        final ContentResolver cr = mContext.getContentResolver();
        switch (ns) {
            case "global": Settings.Global.putString(cr, key, value); break;
            case "secure": Settings.Secure.putStringForUser(cr, key, value, USER); break;
            default: Settings.System.putStringForUser(cr, key, value, USER); break;
        }
    }

    private static Uri settingUri(String ns, String key) {
        switch (ns) {
            case "global": return Settings.Global.getUriFor(key);
            case "secure": return Settings.Secure.getUriFor(key);
            default: return Settings.System.getUriFor(key);
        }
    }

    @GuardedBy("mLock")
    private void rememberSettingsLocked(Set<String> added) {
        for (String rule : added) {
            final String[] s = parseSetting(rule);
            final String id = s[0] + ':' + s[1];
            if (!mSettingBefore.containsKey(id)) mSettingBefore.put(id, readSetting(s[0], s[1]));
        }
    }

    private void holdSetting(String rule) {
        final String[] s = parseSetting(rule);
        if (s == null) return;
        final String id = s[0] + ':' + s[1];
        if (!Objects.equals(readSetting(s[0], s[1]), s[2])) writeSetting(s[0], s[1], s[2]);
        final ContentObserver observer = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                final String now = readSetting(s[0], s[1]);
                if (Objects.equals(now, s[2])) return;
                LelapPolicy.note("setting", "", id + " was set to " + now);
                writeSetting(s[0], s[1], s[2]);
            }
        };
        synchronized (mLock) {
            final ContentObserver old = mObservers.put(id, observer);
            if (old != null) mContext.getContentResolver().unregisterContentObserver(old);
        }
        mContext.getContentResolver().registerContentObserver(settingUri(s[0], s[1]), false,
                observer, UserHandle.USER_ALL);
    }

    private void releaseSetting(String rule) {
        final String[] s = parseSetting(rule);
        if (s == null) return;
        final String id = s[0] + ':' + s[1];
        final String before;
        synchronized (mLock) {
            // Still pinned to another value by a rule that replaced this one.
            for (String other : mRules.get(SETTING)) {
                if (other.startsWith(id + '=')) return;
            }
            final ContentObserver observer = mObservers.remove(id);
            if (observer != null) mContext.getContentResolver().unregisterContentObserver(observer);
            before = mSettingBefore.remove(id);
            save();
        }
        writeSetting(s[0], s[1], before);
    }

    // Sensors

    /** SensorService reads the file again when the generation property moves. */
    private void writeSensorDeny() {
        try (FileWriter out = new FileWriter(SENSOR_DENY)) {
            for (String needle : rules(SENSOR)) out.write(needle + "\n");
        } catch (IOException e) {
            Slog.w(TAG, "Cannot write " + SENSOR_DENY, e);
            return;
        }
        SystemProperties.set(SENSOR_GEN_PROP,
                Integer.toString(SystemProperties.getInt(SENSOR_GEN_PROP, 0) + 1));
    }

    // Store

    @GuardedBy("mLock")
    private void save() {
        DIR.mkdirs();
        final AtomicFile file = new AtomicFile(STORE);
        FileOutputStream os = null;
        try {
            os = file.startWrite();
            final TypedXmlSerializer x = Xml.resolveSerializer(os);
            x.startDocument(null, true);
            x.startTag(null, "lelap");
            x.attributeInt(null, "defaults", mDefaultsVersion);
            for (int i = 0; i < mRules.size(); i++) {
                for (String value : mRules.valueAt(i)) {
                    x.startTag(null, "rule");
                    x.attribute(null, "kind", mRules.keyAt(i));
                    x.attribute(null, "value", value);
                    x.endTag(null, "rule");
                }
            }
            for (int i = 0; i < mSettingBefore.size(); i++) {
                x.startTag(null, "before");
                x.attribute(null, "id", mSettingBefore.keyAt(i));
                if (mSettingBefore.valueAt(i) != null) {
                    x.attribute(null, "value", mSettingBefore.valueAt(i));
                }
                x.endTag(null, "before");
            }
            x.endTag(null, "lelap");
            x.endDocument();
            file.finishWrite(os);
        } catch (IOException e) {
            if (os != null) file.failWrite(os);
            Slog.e(TAG, "Cannot save rules", e);
        }
    }

    @GuardedBy("mLock")
    private void load() {
        if (!STORE.exists()) return;
        try (FileInputStream in = new AtomicFile(STORE).openRead()) {
            final TypedXmlPullParser p = Xml.resolvePullParser(in);
            int type;
            while ((type = p.next()) != XmlPullParser.END_DOCUMENT) {
                if (type != XmlPullParser.START_TAG) continue;
                if ("lelap".equals(p.getName())) {
                    mDefaultsVersion = p.getAttributeInt(null, "defaults", 0);
                } else if ("rule".equals(p.getName())) {
                    final ArraySet<String> set = mRules.get(p.getAttributeValue(null, "kind"));
                    final String value = p.getAttributeValue(null, "value");
                    if (set != null && value != null) set.add(value);
                } else if ("before".equals(p.getName())) {
                    mSettingBefore.put(p.getAttributeValue(null, "id"),
                            p.getAttributeValue(null, "value"));
                }
            }
        } catch (Exception e) {
            Slog.e(TAG, "Cannot read rules, starting with none", e);
            for (ArraySet<String> set : mRules.values()) set.clear();
            mSettingBefore.clear();
        }
    }

    /** Seeds safe default-ON anti-tracking & Ad Privacy cuts once on fresh/upgraded installs. */
    @GuardedBy("mLock")
    private void seedDefaultsLocked() {
        if (mDefaultsVersion >= DEFAULTS_VERSION) return;
        final ArraySet<String> pkgs = mRules.get(PACKAGE);
        pkgs.add("com.android.adservices.api");
        pkgs.add("com.android.ondevicepersonalization.services");
        pkgs.add("com.android.federatedcompute.services");

        final ArraySet<String> comps = mRules.get(COMPONENT);
        comps.add("com.google.android.gms/com.google.android.gms.clearcut.uploader.QosUploaderService");
        comps.add("com.google.android.gms/com.google.android.gms.westworld.WestworldService");
        comps.add("com.google.android.gms/com.google.android.gms.usagereporting.service.UsageReportingIntentService");
        comps.add("com.google.android.gms/com.google.android.gms.ads.jams.NegotiationService");
        comps.add("com.google.android.gms/com.google.android.gms.ads.social.GcmSchedulerWakeupService");
        comps.add("com.google.android.gms/com.google.android.gms.measurement.PackageMeasurementTaskService");

        final ArraySet<String> sets = mRules.get(SETTING);
        sets.add("global:adservices_enabled=0");
        sets.add("secure:adid_enabled=0");
        sets.add("secure:limit_ad_tracking=1");
        sets.add("global:multi_cb=0");
        sets.add("global:dropbox:dumpsys:usagestats=disabled");
        sets.add("global:dropbox:dumpsys:package=disabled");
        sets.add("global:dropbox:dumpsys:batterystats=disabled");
        sets.add("global:dropbox:dumpsys:account=disabled");
        sets.add("global:dropbox:dumpsys:procstats=disabled");
        sets.add("global:dropbox:event_log=disabled");
        sets.add("global:dropbox:event_data=disabled");
        sets.add("global:activity_starts_logging_enabled=0");
        sets.add("global:send_action_app_error=0");

        mDefaultsVersion = DEFAULTS_VERSION;
        save();
    }
}
