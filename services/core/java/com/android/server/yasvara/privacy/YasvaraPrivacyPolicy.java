/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.yasvara.privacy;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.AppOpsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Slog;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Dynamic, config-driven privacy policy engine for Yasvara OS.
 *
 * Reads base rules from {@code /system_ext/etc/yasvara/privacy_policy.json} and optional
 * runtime overrides from {@code /data/system/yasvara/privacy_override.json}. Zero hardcoded
 * package, component, action, or metadata lists exist in Java; every hot-path gate is a
 * single volatile snapshot load.
 */
public final class YasvaraPrivacyPolicy {
    private static final String TAG = "YasvaraPrivacy";
    public static final String SERVICE_NAME = "yasvara_privacy";

    private static final File BASE_CONFIG = new File("/system_ext/etc/yasvara/privacy_policy.json");
    private static final File OVERRIDE_CONFIG = new File("/data/system/yasvara/privacy_override.json");
    private static final int MAX_CONFIG_BYTES = 512 * 1024;

    private static final Snapshot EMPTY = new Snapshot(
            false,
            new ArrayMap<>(),
            new ArraySet<>(),
            new ArraySet<>(),
            new ArraySet<>(),
            new ArrayMap<>(),
            new ArrayMap<>(),
            new ArrayMap<>(),
            new ArraySet<>());

    private static volatile Snapshot sCurrent = EMPTY;

    private static final AtomicLong sComponentBlocks = new AtomicLong();
    private static final AtomicLong sJobsDropped = new AtomicLong();
    private static final AtomicLong sBroadcastDrops = new AtomicLong();
    private static final AtomicLong sMetadataInjections = new AtomicLong();
    private static final AtomicLong sAppOpsIgnores = new AtomicLong();
    private static final AtomicLong sSettingWriteDrops = new AtomicLong();
    private static final AtomicLong sClearcutNoOpBinds = new AtomicLong();
    private static final AtomicLong sClearcutLogsDropped = new AtomicLong();
    private static final AtomicLong sSilentInstallBlocks = new AtomicLong();

    private static final ClearcutNoOpSink sClearcutSink =
            new ClearcutNoOpSink(sClearcutLogsDropped);

    private YasvaraPrivacyPolicy() {}

    static final class ComponentRule {
        final ArraySet<String> exact;
        final String[] prefixes;

        ComponentRule(ArraySet<String> exact, String[] prefixes) {
            this.exact = exact;
            this.prefixes = prefixes;
        }

        boolean matches(String className) {
            if (className == null || className.isEmpty()) return false;
            if (exact.contains(className)) return true;
            for (String p : prefixes) {
                if (className.startsWith(p)) return true;
            }
            return false;
        }
    }

    static final class SettingPin {
        final String key;
        final String value;
        final ArraySet<String> denyWritePackages;

        SettingPin(String key, String value, ArraySet<String> denyWritePackages) {
            this.key = key;
            this.value = value;
            this.denyWritePackages = denyWritePackages;
        }
    }

    static final class Snapshot {
        final boolean enabled;
        final ArrayMap<String, ComponentRule> componentRules;
        final ArraySet<String> broadcastDrops;
        final ArraySet<String> clearcutNoOpActions;
        final ArraySet<String> metadataExcludes;
        final ArrayMap<String, Boolean> metadataBooleans;
        final ArrayMap<String, int[]> appOpsIgnore;
        final ArrayMap<String, SettingPin> globalPins;
        final ArraySet<String> silentInstallBlocks;

        Snapshot(boolean enabled,
                ArrayMap<String, ComponentRule> componentRules,
                ArraySet<String> broadcastDrops,
                ArraySet<String> clearcutNoOpActions,
                ArraySet<String> metadataExcludes,
                ArrayMap<String, Boolean> metadataBooleans,
                ArrayMap<String, int[]> appOpsIgnore,
                ArrayMap<String, SettingPin> globalPins,
                ArraySet<String> silentInstallBlocks) {
            this.enabled = enabled;
            this.componentRules = componentRules;
            this.broadcastDrops = broadcastDrops;
            this.clearcutNoOpActions = clearcutNoOpActions;
            this.metadataExcludes = metadataExcludes;
            this.metadataBooleans = metadataBooleans;
            this.appOpsIgnore = appOpsIgnore;
            this.globalPins = globalPins;
            this.silentInstallBlocks = silentInstallBlocks;
        }
    }

    public static void reload() {
        final Snapshot loaded = loadFromDisk();
        sCurrent = loaded;
        Slog.i(TAG, "Loaded policy: enabled=" + loaded.enabled
                + " compPkgs=" + loaded.componentRules.size()
                + " dropActions=" + loaded.broadcastDrops.size()
                + " clearcutNoOpActions=" + loaded.clearcutNoOpActions.size()
                + " metaKeys=" + loaded.metadataBooleans.size()
                + " appOpPkgs=" + loaded.appOpsIgnore.size()
                + " globalPins=" + loaded.globalPins.size()
                + " silentInstallBlocks=" + loaded.silentInstallBlocks.size());
    }

    public static boolean isSilentInstallBlocked(@Nullable String packageName) {
        final Snapshot s = sCurrent;
        if (!s.enabled || packageName == null || s.silentInstallBlocks.isEmpty()) return false;
        if (s.silentInstallBlocks.contains(packageName)) {
            sSilentInstallBlocks.incrementAndGet();
            return true;
        }
        return false;
    }

    public static boolean isComponentDenied(@Nullable String packageName,
            @Nullable String className) {
        final Snapshot s = sCurrent;
        if (!s.enabled || packageName == null || className == null
                || s.componentRules.isEmpty()) {
            return false;
        }
        final ComponentRule rule = s.componentRules.get(packageName);
        if (rule == null) return false;
        if (rule.matches(className)) {
            sComponentBlocks.incrementAndGet();
            return true;
        }
        return false;
    }

    public static boolean isJobDenied(@Nullable String packageName,
            @Nullable String className) {
        final Snapshot s = sCurrent;
        if (!s.enabled || packageName == null || className == null
                || s.componentRules.isEmpty()) {
            return false;
        }
        final ComponentRule rule = s.componentRules.get(packageName);
        if (rule == null) return false;
        if (rule.matches(className)) {
            sJobsDropped.incrementAndGet();
            return true;
        }
        return false;
    }

    public static boolean isBroadcastDropped(@Nullable String action) {
        final Snapshot s = sCurrent;
        if (!s.enabled || action == null || s.broadcastDrops.isEmpty()) return false;
        if (s.broadcastDrops.contains(action)) {
            sBroadcastDrops.incrementAndGet();
            return true;
        }
        return false;
    }

    public static boolean isClearcutNoOpAction(@Nullable String action) {
        final Snapshot s = sCurrent;
        if (!s.enabled || action == null || s.clearcutNoOpActions.isEmpty()) return false;
        if (s.clearcutNoOpActions.contains(action)) {
            sClearcutNoOpBinds.incrementAndGet();
            return true;
        }
        return false;
    }

    public static IBinder getClearcutNoOpBroker() {
        return sClearcutSink.getBrokerBinder();
    }

    public static boolean shouldInjectMetadata(@Nullable String packageName) {
        final Snapshot s = sCurrent;
        if (!s.enabled || packageName == null || s.metadataBooleans.isEmpty()) return false;
        return !s.metadataExcludes.contains(packageName);
    }

    @Nullable
    public static Bundle applyMetadataInjections(@Nullable String packageName,
            @Nullable Bundle existing) {
        final Snapshot s = sCurrent;
        if (!s.enabled || packageName == null || s.metadataBooleans.isEmpty()
                || s.metadataExcludes.contains(packageName)) {
            return existing;
        }
        final Bundle out = existing != null ? new Bundle(existing) : new Bundle();
        final int n = s.metadataBooleans.size();
        for (int i = 0; i < n; i++) {
            out.putBoolean(s.metadataBooleans.keyAt(i), s.metadataBooleans.valueAt(i));
        }
        sMetadataInjections.incrementAndGet();
        return out;
    }

    public static boolean isOpIgnored(@Nullable String packageName, int opCode) {
        final Snapshot s = sCurrent;
        if (!s.enabled || packageName == null || s.appOpsIgnore.isEmpty()) return false;
        final int[] ops = s.appOpsIgnore.get(packageName);
        if (ops == null) return false;
        for (int op : ops) {
            if (op == opCode) {
                sAppOpsIgnores.incrementAndGet();
                return true;
            }
        }
        return false;
    }

    @Nullable
    public static String getPinnedGlobalSetting(@Nullable String key) {
        final Snapshot s = sCurrent;
        if (!s.enabled || key == null || s.globalPins.isEmpty()) return null;
        final SettingPin pin = s.globalPins.get(key);
        return pin != null ? pin.value : null;
    }

    public static boolean isGlobalSettingWriteDenied(@Nullable String key,
            @Nullable String callingPackage, @Nullable String newValue, boolean isDelete) {
        final Snapshot s = sCurrent;
        if (!s.enabled || key == null || s.globalPins.isEmpty()) return false;
        final SettingPin pin = s.globalPins.get(key);
        if (pin == null) return false;
        if (callingPackage == null || !pin.denyWritePackages.contains(callingPackage)) {
            return false;
        }
        if (isDelete || !pin.value.equals(newValue)) {
            sSettingWriteDrops.incrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * Enforces initial component disable state, AppOps ignore modes, and global setting pins
     * once the system is ready. Never throws.
     */
    public static void enforceOnBoot(Context context) {
        final Snapshot s = sCurrent;
        if (!s.enabled) return;

        final long token = Binder.clearCallingIdentity();
        try {
            // 1. Pin global settings (e.g., multi_cb=0) so they are never missing (-1).
            for (int i = 0; i < s.globalPins.size(); i++) {
                final SettingPin pin = s.globalPins.valueAt(i);
                try {
                    final String cur = Settings.Global.getString(
                            context.getContentResolver(), pin.key);
                    if (!pin.value.equals(cur)) {
                        Settings.Global.putString(
                                context.getContentResolver(), pin.key, pin.value);
                    }
                } catch (RuntimeException e) {
                    Slog.w(TAG, "Failed pinning global setting " + pin.key, e);
                }
            }

            // 2. Disable matching components via PackageManager (exact + prefix match).
            final PackageManager pm = context.getPackageManager();
            int disabledCount = 0;
            for (int i = 0; i < s.componentRules.size(); i++) {
                final String pkg = s.componentRules.keyAt(i);
                final ComponentRule rule = s.componentRules.valueAt(i);
                disabledCount += disableMatchingComponents(pm, pkg, rule);
            }

            // 3. Apply AppOps ignore rules (e.g., com.android.vending GET_USAGE_STATS).
            final AppOpsManager appOps = context.getSystemService(AppOpsManager.class);
            if (appOps != null) {
                for (int i = 0; i < s.appOpsIgnore.size(); i++) {
                    final String pkg = s.appOpsIgnore.keyAt(i);
                    final int[] ops = s.appOpsIgnore.valueAt(i);
                    try {
                        final int uid = pm.getPackageUidAsUser(pkg, UserHandle.USER_SYSTEM);
                        for (int op : ops) {
                            appOps.setMode(op, uid, pkg, AppOpsManager.MODE_IGNORED);
                        }
                    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
                        Slog.w(TAG, "Failed enforcing AppOps for " + pkg, e);
                    }
                }
            }

            Slog.i(TAG, "Boot enforcement complete: disabled=" + disabledCount
                    + " pins=" + s.globalPins.size()
                    + " appOpPkgs=" + s.appOpsIgnore.size());
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static int disableMatchingComponents(PackageManager pm, String pkg,
            ComponentRule rule) {
        int count = 0;
        final int flags = PackageManager.GET_SERVICES
                | PackageManager.GET_RECEIVERS
                | PackageManager.GET_ACTIVITIES
                | PackageManager.GET_PROVIDERS
                | PackageManager.MATCH_DISABLED_COMPONENTS
                | PackageManager.MATCH_DIRECT_BOOT_AWARE
                | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
        final PackageInfo pi;
        try {
            pi = pm.getPackageInfo(pkg, flags);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return 0;
        }
        final ArraySet<String> candidates = new ArraySet<>();
        if (pi.services != null) {
            for (var ci : pi.services) candidates.add(ci.name);
        }
        if (pi.receivers != null) {
            for (var ci : pi.receivers) candidates.add(ci.name);
        }
        if (pi.activities != null) {
            for (var ci : pi.activities) candidates.add(ci.name);
        }
        if (pi.providers != null) {
            for (var ci : pi.providers) candidates.add(ci.name);
        }
        for (int i = 0; i < candidates.size(); i++) {
            final String cls = candidates.valueAt(i);
            if (!rule.matches(cls)) continue;
            final ComponentName cn = new ComponentName(pkg, cls);
            try {
                final int cur = pm.getComponentEnabledSetting(cn);
                if (cur != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    pm.setComponentEnabledSetting(cn,
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                            PackageManager.DONT_KILL_APP);
                    count++;
                }
            } catch (RuntimeException e) {
                Slog.w(TAG, "Could not disable " + cn.flattenToShortString(), e);
            }
        }
        return count;
    }

    public static Binder createDumpService(Context context) {
        return new Binder() {
            @Override
            protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
                if (Binder.getCallingUid() != Process.ROOT_UID
                        && Binder.getCallingUid() != Process.SHELL_UID
                        && Binder.getCallingUid() != Process.SYSTEM_UID) {
                    pw.println("Permission Denial");
                    return;
                }
                if (args != null && args.length > 0 && "reload".equals(args[0])) {
                    reload();
                    enforceOnBoot(context);
                    pw.println("Reloaded and re-enforced YasvaraPrivacyPolicy.");
                }
                final Snapshot s = sCurrent;
                pw.println("YasvaraPrivacyPolicy:");
                pw.println("  enabled: " + s.enabled);
                pw.println("  baseConfig: " + BASE_CONFIG.getPath()
                        + " (exists=" + BASE_CONFIG.exists() + ")");
                pw.println("  overrideConfig: " + OVERRIDE_CONFIG.getPath()
                        + " (exists=" + OVERRIDE_CONFIG.exists() + ")");
                pw.println("  componentRulePackages: " + s.componentRules.size());
                pw.println("  broadcastDropActions: " + s.broadcastDrops.size());
                pw.println("  clearcutNoOpActions: " + s.clearcutNoOpActions.size());
                pw.println("  metadataBooleanKeys: " + s.metadataBooleans.size());
                pw.println("  appOpsIgnorePackages: " + s.appOpsIgnore.size());
                pw.println("  globalSettingPins: " + s.globalPins.size());
                pw.println("  silentInstallBlockPackages: " + s.silentInstallBlocks.size());
                pw.println("  stats:");
                pw.println("    componentResurrectionBlocked: " + sComponentBlocks.get());
                pw.println("    jobsDropped: " + sJobsDropped.get());
                pw.println("    broadcastsDropped: " + sBroadcastDrops.get());
                pw.println("    metadataInjected: " + sMetadataInjections.get());
                pw.println("    appOpsIgnored: " + sAppOpsIgnores.get());
                pw.println("    settingWritesDropped: " + sSettingWriteDrops.get());
                pw.println("    clearcutNoOpBinds: " + sClearcutNoOpBinds.get());
                pw.println("    clearcutLogsDropped: " + sClearcutLogsDropped.get());
                pw.println("    silentInstallsBlocked: " + sSilentInstallBlocks.get());
            }
        };
    }

    private static Snapshot loadFromDisk() {
        JSONObject root = readJson(BASE_CONFIG);
        if (root == null) {
            return EMPTY;
        }
        final JSONObject override = readJson(OVERRIDE_CONFIG);
        if (override != null) {
            mergeOverride(root, override);
        }
        final boolean enabled = root.optBoolean("enabled", true);
        if (!enabled) {
            return EMPTY;
        }

        // 1. component_deny_rules
        final ArrayMap<String, ComponentRule> compRules = new ArrayMap<>();
        final JSONObject compObj = root.optJSONObject("component_deny_rules");
        if (compObj != null) {
            final Iterator<String> it = compObj.keys();
            while (it.hasNext()) {
                final String pkg = it.next();
                final JSONObject ruleObj = compObj.optJSONObject(pkg);
                if (ruleObj == null) continue;
                final ArraySet<String> exact = new ArraySet<>();
                final JSONArray exactArr = ruleObj.optJSONArray("exact");
                if (exactArr != null) {
                    for (int i = 0; i < exactArr.length(); i++) {
                        final String v = exactArr.optString(i, null);
                        if (v != null && !v.isEmpty()) exact.add(v);
                    }
                }
                final List<String> prefixes = new ArrayList<>();
                final JSONArray prefArr = ruleObj.optJSONArray("prefixes");
                if (prefArr != null) {
                    for (int i = 0; i < prefArr.length(); i++) {
                        final String v = prefArr.optString(i, null);
                        if (v != null && !v.isEmpty()) prefixes.add(v);
                    }
                }
                if (!exact.isEmpty() || !prefixes.isEmpty()) {
                    compRules.put(pkg, new ComponentRule(exact, prefixes.toArray(new String[0])));
                }
            }
        }

        // 2. broadcast_drop_actions
        final ArraySet<String> dropActions = new ArraySet<>();
        final JSONArray dropArr = root.optJSONArray("broadcast_drop_actions");
        if (dropArr != null) {
            for (int i = 0; i < dropArr.length(); i++) {
                final String v = dropArr.optString(i, null);
                if (v != null && !v.isEmpty()) dropActions.add(v);
            }
        }

        // 2b. clearcut_noop_actions
        final ArraySet<String> clearcutNoOpActions = new ArraySet<>();
        final JSONArray clearcutArr = root.optJSONArray("clearcut_noop_actions");
        if (clearcutArr != null) {
            for (int i = 0; i < clearcutArr.length(); i++) {
                final String v = clearcutArr.optString(i, null);
                if (v != null && !v.isEmpty()) clearcutNoOpActions.add(v);
            }
        }

        // 3. metadata_injections
        final ArraySet<String> metaExcludes = new ArraySet<>();
        final ArrayMap<String, Boolean> metaBooleans = new ArrayMap<>();
        final JSONObject metaObj = root.optJSONObject("metadata_injections");
        if (metaObj != null) {
            final JSONArray excl = metaObj.optJSONArray("exclude_packages");
            if (excl != null) {
                for (int i = 0; i < excl.length(); i++) {
                    final String v = excl.optString(i, null);
                    if (v != null && !v.isEmpty()) metaExcludes.add(v);
                }
            }
            final JSONObject bools = metaObj.optJSONObject("booleans");
            if (bools != null) {
                final Iterator<String> it = bools.keys();
                while (it.hasNext()) {
                    final String k = it.next();
                    metaBooleans.put(k, bools.optBoolean(k));
                }
            }
        }

        // 4. appops_ignore
        final ArrayMap<String, int[]> appOps = new ArrayMap<>();
        final JSONArray opsArr = root.optJSONArray("appops_ignore");
        if (opsArr != null) {
            for (int i = 0; i < opsArr.length(); i++) {
                final JSONObject entry = opsArr.optJSONObject(i);
                if (entry == null) continue;
                final String pkg = entry.optString("package", null);
                final JSONArray opNames = entry.optJSONArray("ops");
                if (pkg == null || pkg.isEmpty() || opNames == null) continue;
                final List<Integer> codes = new ArrayList<>();
                for (int j = 0; j < opNames.length(); j++) {
                    final String opName = opNames.optString(j, null);
                    if (opName == null) continue;
                    final int code = resolveOpCode(opName);
                    if (code >= 0) codes.add(code);
                }
                if (!codes.isEmpty()) {
                    final int[] arr = new int[codes.size()];
                    for (int j = 0; j < codes.size(); j++) arr[j] = codes.get(j);
                    appOps.put(pkg, arr);
                }
            }
        }

        // 5. settings_pins
        final ArrayMap<String, SettingPin> globalPins = new ArrayMap<>();
        final JSONArray pinsArr = root.optJSONArray("settings_pins");
        if (pinsArr != null) {
            for (int i = 0; i < pinsArr.length(); i++) {
                final JSONObject entry = pinsArr.optJSONObject(i);
                if (entry == null) continue;
                if (!"global".equals(entry.optString("table", ""))) continue;
                final String key = entry.optString("key", null);
                final String val = entry.optString("value", null);
                if (key == null || key.isEmpty() || val == null) continue;
                final ArraySet<String> denyPkgs = new ArraySet<>();
                final JSONArray pkgs = entry.optJSONArray("deny_write_packages");
                if (pkgs != null) {
                    for (int j = 0; j < pkgs.length(); j++) {
                        final String p = pkgs.optString(j, null);
                        if (p != null && !p.isEmpty()) denyPkgs.add(p);
                    }
                }
                globalPins.put(key, new SettingPin(key, val, denyPkgs));
            }
        }

        // 6. silent_install_block_packages
        final ArraySet<String> silentInstallBlocks = new ArraySet<>();
        final JSONArray silentArr = root.optJSONArray("silent_install_block_packages");
        if (silentArr != null) {
            for (int i = 0; i < silentArr.length(); i++) {
                final String v = silentArr.optString(i, null);
                if (v != null && !v.isEmpty()) silentInstallBlocks.add(v);
            }
        }

        return new Snapshot(true, compRules, dropActions, clearcutNoOpActions, metaExcludes,
                metaBooleans, appOps, globalPins, silentInstallBlocks);
    }

    private static int resolveOpCode(String opName) {
        try {
            final int direct = AppOpsManager.strOpToOp(opName);
            if (direct >= 0) return direct;
        } catch (IllegalArgumentException ignored) {
        }
        final String prefixed = opName.startsWith("android:")
                ? opName : "android:" + opName.toLowerCase();
        try {
            return AppOpsManager.strOpToOp(prefixed);
        } catch (IllegalArgumentException e) {
            Slog.w(TAG, "Unknown AppOp name in privacy policy: " + opName);
            return -1;
        }
    }

    private static void mergeOverride(JSONObject base, JSONObject override) {
        final Iterator<String> it = override.keys();
        while (it.hasNext()) {
            final String k = it.next();
            try {
                base.put(k, override.get(k));
            } catch (JSONException ignored) {
            }
        }
    }

    @Nullable
    private static JSONObject readJson(File file) {
        if (!file.exists() || !file.isFile()) return null;
        final long len = file.length();
        if (len <= 0 || len > MAX_CONFIG_BYTES) return null;
        try (FileInputStream fis = new FileInputStream(file)) {
            final byte[] buf = fis.readNBytes((int) len);
            return new JSONObject(new String(buf, StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            Slog.w(TAG, "Failed reading " + file.getPath(), e);
            return null;
        }
    }

    /**
     * Wire-compatible no-op Binder sink for GMS Clearcut
     * ({@code com.google.android.gms.clearcut.service.START}).
     *
     * Handles {@code IGmsServiceBroker.getService} (tx 46) -> {@code IGmsCallbacks}
     * {@code onPostInitCompleteWithConnectionInfo} (tx 3) advertising {@code log_error(v1)} and
     * {@code client_side_batching(v2)}, and {@code IClearcutLoggerService} oneway calls
     * (tx 1 {@code logEvent}, tx 8 {@code logError}, tx 9 {@code logBatchedEvents}) with
     * immediate {@code Status.RESULT_SUCCESS} callbacks.
     */
    private static final class ClearcutNoOpSink {
        private static final String DESC_GMS_BROKER =
                "com.google.android.gms.common.internal.IGmsServiceBroker";
        private static final String DESC_GMS_CALLBACKS =
                "com.google.android.gms.common.internal.IGmsCallbacks";
        private static final String DESC_CLEARCUT_SERVICE =
                "com.google.android.gms.clearcut.internal.IClearcutLoggerService";
        private static final String DESC_CLEARCUT_CALLBACKS =
                "com.google.android.gms.clearcut.internal.IClearcutLoggerCallbacks";

        private static final int TX_GMS_GET_SERVICE = 46;
        private static final int TX_GMS_CB_POST_INIT_WITH_INFO = 3;

        private static final int TX_CLEARCUT_LOG_EVENT = 1;
        private static final int TX_CLEARCUT_LOG_ERROR = 8;
        private static final int TX_CLEARCUT_LOG_BATCHED = 9;

        private static final int TX_CLEARCUT_CB_LOG_EVENT = 1;
        private static final int TX_CLEARCUT_CB_LOG_ERROR = 8;
        private static final int TX_CLEARCUT_CB_LOG_BATCHED = 9;

        private static final int SAFE_PARCEL_OBJECT_HEADER = 20293; // 0x4f45

        private final AtomicLong mLogsDropped;
        private final Binder mLoggerBinder;
        private final Binder mBrokerBinder;

        ClearcutNoOpSink(AtomicLong logsDropped) {
            mLogsDropped = logsDropped;
            mLoggerBinder = new NoOpClearcutLoggerBinder();
            mBrokerBinder = new NoOpGmsBrokerBinder();
        }

        IBinder getBrokerBinder() {
            return mBrokerBinder;
        }

        private final class NoOpGmsBrokerBinder extends Binder {
            NoOpGmsBrokerBinder() {
                attachInterface(null, DESC_GMS_BROKER);
            }

            @Override
            protected boolean onTransact(int code, @NonNull Parcel data, @Nullable Parcel reply,
                    int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) {
                    if (reply != null) {
                        reply.writeString(DESC_GMS_BROKER);
                    }
                    return true;
                }
                if (code == TX_GMS_GET_SERVICE) {
                    data.enforceInterface(DESC_GMS_BROKER);
                    final IBinder callback = data.readStrongBinder();
                    if (callback != null) {
                        sendPostInitWithConnectionInfo(callback, mLoggerBinder);
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            }
        }

        private final class NoOpClearcutLoggerBinder extends Binder {
            NoOpClearcutLoggerBinder() {
                attachInterface(null, DESC_CLEARCUT_SERVICE);
            }

            @Override
            protected boolean onTransact(int code, @NonNull Parcel data, @Nullable Parcel reply,
                    int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) {
                    if (reply != null) {
                        reply.writeString(DESC_CLEARCUT_SERVICE);
                    }
                    return true;
                }
                switch (code) {
                    case TX_CLEARCUT_LOG_EVENT: {
                        data.enforceInterface(DESC_CLEARCUT_SERVICE);
                        final IBinder cb = data.readStrongBinder();
                        mLogsDropped.incrementAndGet();
                        if (cb != null) {
                            sendClearcutStatusCallback(cb, TX_CLEARCUT_CB_LOG_EVENT);
                        }
                        return true;
                    }
                    case TX_CLEARCUT_LOG_ERROR: {
                        data.enforceInterface(DESC_CLEARCUT_SERVICE);
                        final IBinder cb = data.readStrongBinder();
                        mLogsDropped.incrementAndGet();
                        if (cb != null) {
                            sendClearcutVoidCallback(cb, TX_CLEARCUT_CB_LOG_ERROR);
                        }
                        return true;
                    }
                    case TX_CLEARCUT_LOG_BATCHED: {
                        data.enforceInterface(DESC_CLEARCUT_SERVICE);
                        final IBinder cb = data.readStrongBinder();
                        mLogsDropped.incrementAndGet();
                        if (cb != null) {
                            sendClearcutStatusCallback(cb, TX_CLEARCUT_CB_LOG_BATCHED);
                        }
                        return true;
                    }
                    default: {
                        if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) {
                            mLogsDropped.incrementAndGet();
                            if (reply != null) {
                                reply.writeNoException();
                            }
                            return true;
                        }
                        return super.onTransact(code, data, reply, flags);
                    }
                }
            }
        }

        private static void sendPostInitWithConnectionInfo(IBinder callback,
                IBinder serviceBinder) {
            final long ident = Binder.clearCallingIdentity();
            final Parcel cbData = Parcel.obtain();
            try {
                cbData.writeInterfaceToken(DESC_GMS_CALLBACKS);
                cbData.writeInt(0); // ConnectionResult.SUCCESS
                cbData.writeStrongBinder(serviceBinder);
                cbData.writeInt(1); // ConnectionInfo present
                writeConnectionInfo(cbData);
                callback.transact(TX_GMS_CB_POST_INIT_WITH_INFO, cbData, null,
                        IBinder.FLAG_ONEWAY);
            } catch (RemoteException | RuntimeException e) {
                Slog.w(TAG, "ClearcutNoOpSink: failed delivering IGmsCallbacks", e);
            } finally {
                cbData.recycle();
                Binder.restoreCallingIdentity(ident);
            }
        }

        private static void sendClearcutStatusCallback(IBinder callback, int txCode) {
            final long ident = Binder.clearCallingIdentity();
            final Parcel cbData = Parcel.obtain();
            try {
                cbData.writeInterfaceToken(DESC_CLEARCUT_CALLBACKS);
                cbData.writeInt(1); // Status present
                writeSuccessStatus(cbData);
                callback.transact(txCode, cbData, null, IBinder.FLAG_ONEWAY);
            } catch (RemoteException | RuntimeException ignored) {
            } finally {
                cbData.recycle();
                Binder.restoreCallingIdentity(ident);
            }
        }

        private static void sendClearcutVoidCallback(IBinder callback, int txCode) {
            final long ident = Binder.clearCallingIdentity();
            final Parcel cbData = Parcel.obtain();
            try {
                cbData.writeInterfaceToken(DESC_CLEARCUT_CALLBACKS);
                callback.transact(txCode, cbData, null, IBinder.FLAG_ONEWAY);
            } catch (RemoteException | RuntimeException ignored) {
            } finally {
                cbData.recycle();
                Binder.restoreCallingIdentity(ident);
            }
        }

        private static void writeSuccessStatus(Parcel p) {
            final int objStart = beginSafeParcelField(p, SAFE_PARCEL_OBJECT_HEADER);
            writeSafeParcelInt(p, 1, 0); // statusCode = RESULT_SUCCESS
            endSafeParcelField(p, objStart);
        }

        private static void writeConnectionInfo(Parcel p) {
            final int objStart = beginSafeParcelField(p, SAFE_PARCEL_OBJECT_HEADER);
            final int arrStart = beginSafeParcelField(p, 2);
            p.writeInt(2);
            writeTypedElementFeature(p, "log_error", 1L);
            writeTypedElementFeature(p, "client_side_batching", 2L);
            endSafeParcelField(p, arrStart);
            writeSafeParcelInt(p, 3, 0);
            endSafeParcelField(p, objStart);
        }

        private static void writeTypedElementFeature(Parcel p, String name, long version) {
            final int lenPos = p.dataPosition();
            p.writeInt(0);
            final int contentStart = p.dataPosition();

            final int objStart = beginSafeParcelField(p, SAFE_PARCEL_OBJECT_HEADER);
            final int nameStart = beginSafeParcelField(p, 1);
            p.writeString(name);
            endSafeParcelField(p, nameStart);
            writeSafeParcelInt(p, 2, -1);
            writeSafeParcelLong(p, 3, version);
            writeSafeParcelInt(p, 4, 1);
            endSafeParcelField(p, objStart);

            final int contentEnd = p.dataPosition();
            p.setDataPosition(lenPos);
            p.writeInt(contentEnd - contentStart);
            p.setDataPosition(contentEnd);
        }

        private static int beginSafeParcelField(Parcel p, int fieldId) {
            p.writeInt(0xFFFF0000 | (fieldId & 0xFFFF));
            p.writeInt(0);
            return p.dataPosition();
        }

        private static void endSafeParcelField(Parcel p, int startPos) {
            final int endPos = p.dataPosition();
            p.setDataPosition(startPos - 4);
            p.writeInt(endPos - startPos);
            p.setDataPosition(endPos);
        }

        private static void writeSafeParcelInt(Parcel p, int fieldId, int value) {
            p.writeInt((4 << 16) | (fieldId & 0xFFFF));
            p.writeInt(value);
        }

        private static void writeSafeParcelLong(Parcel p, int fieldId, long value) {
            p.writeInt((8 << 16) | (fieldId & 0xFFFF));
            p.writeLong(value);
        }
    }
}
