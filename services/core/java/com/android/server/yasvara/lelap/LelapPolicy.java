/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.yasvara.lelap;

import android.app.ActivityManager;
import android.content.Intent;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.ArrayMap;
import android.util.ArraySet;

import com.android.internal.annotations.GuardedBy;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * What the gates in the power manager, process list, broadcast queue and job scheduler read.
 * A snapshot is immutable and swapped whole; with no rules every gate is one volatile load.
 */
public final class LelapPolicy {
    private static final LelapPolicy EMPTY = new LelapPolicy(
            new ArrayMap<>(), new ArraySet<>(), new ArraySet<>(), new ArraySet<>(), new ArraySet<>(),
            new String[0][]);
    private static final int MAX_EVENTS = 512;
    private static final long EVENT_REPEAT_MS = 10 * 60 * 1000;

    private static volatile LelapPolicy sCurrent = EMPTY;
    /** Strict packages the owner has not opened since they were put to sleep. */
    private static final Set<String> sAsleep = ConcurrentHashMap.newKeySet();
    /** Sorted appIds of currently asleep strict packages for lock-free wakelock gating. */
    private static volatile int[] sAsleepAppIds = new int[0];
    private static final Object sAsleepAppIdsLock = new Object();
    /** Uptime timestamp of the last wake per package to prevent cold-start reconcile races. */
    private static final ConcurrentHashMap<String, Long> sWakeTimeMs = new ConcurrentHashMap<>();
    static final long WAKE_GRACE_MS = 5 * 1000;
    private static volatile Consumer<String> sOnWake;
    /** Active User-Initiated Data Transfer Job count per source package. */
    private static final ConcurrentHashMap<String, Integer> sActiveUij = new ConcurrentHashMap<>();
    private static volatile Consumer<String> sOnUijEnded;
    /** No-boot packages the owner has explicitly opened at least once in this boot. */
    private static final Set<String> sLaunchedThisBoot = ConcurrentHashMap.newKeySet();

    /**
     * Sleeping packages with a widget on a home screen, and the components that draw it. These
     * are never stopped, so the widget stays live; one of its components may wake the process
     * for a short window.
     */
    private static final ConcurrentHashMap<String, Set<String>> sWidgets =
            new ConcurrentHashMap<>();
    /**
     * Manifest widget providers of strict packages. Bound widgets are readable only after the
     * first reconcile past unlock, but AppWidgetService updates every widget at unlock, so these
     * stand in until then.
     */
    private static final ConcurrentHashMap<String, Set<String>> sProviders =
            new ConcurrentHashMap<>();
    private static volatile boolean sWidgetsKnown;
    private static final ConcurrentHashMap<String, Long> sWindowEnd = new ConcurrentHashMap<>();
    static final long WIDGET_WINDOW_MS = 20 * 1000;
    private static volatile Consumer<String> sOnWidgetWindow;

    private static final Object sEventLock = new Object();
    @GuardedBy("sEventLock")
    private static final ArrayDeque<String> sEvents = new ArrayDeque<>();
    @GuardedBy("sEventLock")
    private static final ArrayMap<String, Long> sLastEvent = new ArrayMap<>();

    private final ArrayMap<String, Integer> mStrictAppIds;
    private final ArraySet<String> mStrict;
    private final ArraySet<String> mNoBoot;
    private final ArraySet<String> mNoChain;
    private final ArraySet<String> mPush;
    /** Pairs of package ("*" for any) and a substring of the job's class or trace tag. */
    private final String[][] mJobs;

    LelapPolicy(ArrayMap<String, Integer> strictAppIds, ArraySet<String> strict,
            ArraySet<String> noBoot, ArraySet<String> noChain, ArraySet<String> push,
            String[][] jobs) {
        mStrictAppIds = strictAppIds;
        mStrict = strict;
        mNoBoot = noBoot;
        mNoChain = noChain;
        mPush = push;
        mJobs = jobs;
    }

    static void set(LelapPolicy policy) {
        sCurrent = policy;
        sAsleep.retainAll(policy.mStrict);
        sWakeTimeMs.keySet().retainAll(policy.mStrict);
        sLaunchedThisBoot.retainAll(policy.mNoBoot);
        sWidgets.keySet().retainAll(policy.mStrict);
        sProviders.keySet().retainAll(policy.mStrict);
        rebuildAsleepAppIds();
    }

    private static void rebuildAsleepAppIds() {
        synchronized (sAsleepAppIdsLock) {
            final ArrayMap<String, Integer> map = sCurrent.mStrictAppIds;
            if (sAsleep.isEmpty() || map.isEmpty()) {
                sAsleepAppIds = new int[0];
                return;
            }
            final int[] ids = new int[sAsleep.size()];
            int n = 0;
            for (String pkg : sAsleep) {
                final Integer appId = map.get(pkg);
                if (appId != null) ids[n++] = appId;
            }
            final int[] trimmed = Arrays.copyOf(ids, n);
            Arrays.sort(trimmed);
            sAsleepAppIds = trimmed;
        }
    }

    /** Called with the package each time a sleeping strict package wakes. */
    static void setWakeListener(Consumer<String> listener) {
        sOnWake = listener;
    }

    /** Called with the package when its last active User-Initiated Job finishes. */
    static void setUijEndedListener(Consumer<String> listener) {
        sOnUijEnded = listener;
    }

    static boolean inWakeGrace(String pkg) {
        final Long wakeMs = sWakeTimeMs.get(pkg);
        return wakeMs != null && (SystemClock.uptimeMillis() - wakeMs) < WAKE_GRACE_MS;
    }

    /** True while the package has at least one active User-Initiated Data Transfer Job. */
    public static boolean hasActiveUij(String pkg) {
        return pkg != null && sActiveUij.containsKey(pkg);
    }

    /** Tracks start/stop of User-Initiated Jobs so active uploads/downloads outlive Share sheets. */
    public static void noteUserInitiatedJob(String pkg, boolean active) {
        if (pkg == null) return;
        if (active) {
            sActiveUij.merge(pkg, 1, Integer::sum);
        } else {
            final Integer remaining = sActiveUij.compute(pkg,
                    (k, v) -> (v == null || v <= 1) ? null : v - 1);
            if (remaining == null) {
                final Consumer<String> listener = sOnUijEnded;
                if (listener != null) listener.accept(pkg);
            }
        }
    }

    static void setProviders(String pkg, Set<String> components) {
        if (components == null || components.isEmpty()) {
            sProviders.remove(pkg);
        } else {
            sProviders.put(pkg, components);
        }
    }

    static void setWidgetsKnown() {
        sWidgetsKnown = true;
    }

    /** Called with the package each time a widget window opens. */
    static void setWidgetWindowListener(Consumer<String> listener) {
        sOnWidgetWindow = listener;
    }

    /** Components in "{package/class}" form, or null when the package has no widget out. */
    static void setWidgetComponents(String pkg, Set<String> components) {
        if (components == null || components.isEmpty()) {
            sWidgets.remove(pkg);
        } else {
            sWidgets.put(pkg, components);
        }
    }

    static boolean hasWidget(String pkg) {
        return sWidgets.containsKey(pkg);
    }

    static boolean inWidgetWindow(String pkg) {
        final Long end = sWindowEnd.get(pkg);
        return end != null && SystemClock.uptimeMillis() < end;
    }

    static boolean isStrict(String pkg) {
        return sCurrent.mStrict.contains(pkg);
    }

    public static boolean isAsleep(String pkg) {
        return sAsleep.contains(pkg);
    }

    /**
     * Packages with {@code OP_RUN_ANY_IN_BACKGROUND = MODE_IGNORED} (whether pinned by Lelap
     * {@code strict} or restricted via Battery settings) have their foreground services demoted
     * and {@code startForeground()} rejected by {@code ActiveServices} once they leave top. Keep
     * active media-playback FGS alive as long as the package is not put to sleep by Lelap so
     * background music continues playing instead of being stopped and frozen.
     */
    public static boolean allowMediaPlaybackFgs(String pkg) {
        return pkg != null && !sAsleep.contains(pkg);
    }

    static void sleep(String pkg) {
        sWakeTimeMs.remove(pkg);
        if (sAsleep.add(pkg)) {
            rebuildAsleepAppIds();
        }
    }

    static void wake(String pkg) {
        sWindowEnd.remove(pkg);
        if (sAsleep.remove(pkg)) {
            markAwake(pkg);
        }
    }

    private static void markAwake(String pkg) {
        sWindowEnd.remove(pkg);
        sWakeTimeMs.put(pkg, SystemClock.uptimeMillis());
        rebuildAsleepAppIds();
        final Consumer<String> listener = sOnWake;
        if (listener != null) listener.accept(pkg);
    }

    /**
     * Records an explicit activity launch so a {@code noboot} app can resume normal background
     * work for the rest of this boot and a sleeping {@code strict} app wakes immediately.
     * Single volatile load when no rules are active.
     */
    public static void noteActivityStart(String pkg) {
        final LelapPolicy p = sCurrent;
        if (p.mNoBoot.isEmpty() && sAsleep.isEmpty()) return;
        if (pkg == null) return;
        if (!p.mNoBoot.isEmpty() && p.mNoBoot.contains(pkg)) {
            sLaunchedThisBoot.add(pkg);
        }
        if (!sAsleep.isEmpty() && sAsleep.remove(pkg)) {
            markAwake(pkg);
        }
    }

    /** True when the package is blocked from boot autostart at all. */
    public static boolean bootStartBlocked(String pkg) {
        final LelapPolicy p = sCurrent;
        if (p.mNoBoot.isEmpty() || pkg == null || !p.mNoBoot.contains(pkg)) return false;
        note("boot", pkg, "deferred-boot");
        return true;
    }

    /** True when the package is in {@code noboot} and has not been opened yet in this boot. */
    public static boolean isBootHeld(String pkg) {
        final LelapPolicy p = sCurrent;
        return !p.mNoBoot.isEmpty() && pkg != null && p.mNoBoot.contains(pkg)
                && !sLaunchedThisBoot.contains(pkg);
    }

    /**
     * Manifest broadcast autostart gate. Always blocks boot/replace broadcasts for {@code noboot}
     * packages, and blocks common auto-wake system broadcasts until the owner opens the app in
     * this boot. Never blocks FCM push (controlled separately by {@code push}).
     */
    public static boolean bootBroadcastBlocked(String pkg, String action) {
        final LelapPolicy p = sCurrent;
        if (p.mNoBoot.isEmpty() || action == null || pkg == null) return false;
        if (!p.mNoBoot.contains(pkg)) return false;
        if (isAlwaysBlockedBootAction(action)) {
            note("boot", pkg, shortAction(action));
            return true;
        }
        if (!sLaunchedThisBoot.contains(pkg) && isPreLaunchWakeAction(action)) {
            note("boot", pkg, shortAction(action));
            return true;
        }
        return false;
    }

    private static boolean isAlwaysBlockedBootAction(String action) {
        switch (action) {
            case Intent.ACTION_BOOT_COMPLETED:
            case Intent.ACTION_LOCKED_BOOT_COMPLETED:
            case Intent.ACTION_MY_PACKAGE_REPLACED:
            case "android.intent.action.QUICKBOOT_POWERON":
            case "com.htc.intent.action.QUICKBOOT_POWERON":
                return true;
            default:
                return false;
        }
    }

    private static boolean isPreLaunchWakeAction(String action) {
        switch (action) {
            case Intent.ACTION_USER_PRESENT:
            case Intent.ACTION_POWER_CONNECTED:
            case Intent.ACTION_POWER_DISCONNECTED:
            case Intent.ACTION_TIME_CHANGED:
            case Intent.ACTION_TIMEZONE_CHANGED:
            case "android.net.conn.CONNECTIVITY_CHANGE":
            case "android.intent.action.PHONE_STATE":
            case "android.intent.action.NEW_OUTGOING_CALL":
            case "android.net.wifi.STATE_CHANGE":
            case "android.net.wifi.SCAN_RESULTS":
                return true;
            default:
                return false;
        }
    }

    private static String shortAction(String action) {
        final int dot = action.lastIndexOf('.');
        return dot >= 0 && dot + 1 < action.length() ? action.substring(dot + 1) : action;
    }

    /**
     * Cross-app cold wakeup gate ({@code nochain}): blocks a third-party app from cold-starting
     * another package via service, content provider, or manifest broadcast. System callers
     * ({@code uid < FIRST_APPLICATION_UID}) and same-app callers are always allowed.
     */
    public static boolean chainBlocked(String targetPkg, int targetUid, int callingUid,
            String callingPkg, String detail) {
        final LelapPolicy p = sCurrent;
        if (p.mNoChain.isEmpty() || targetPkg == null) return false;
        if (callingUid < Process.FIRST_APPLICATION_UID) return false;
        if (UserHandle.getAppId(callingUid) == UserHandle.getAppId(targetUid)) return false;
        if (!p.mNoChain.contains(targetPkg)) return false;
        final String from = callingPkg != null ? callingPkg : ("uid:" + callingUid);
        note("chain", targetPkg, detail + " ← " + from);
        return true;
    }

    /** Fast check used before a ProcessMap lookup in BroadcastSkipPolicy. */
    public static boolean isChainCandidate(String targetPkg, int targetUid, int callingUid,
            String action) {
        final LelapPolicy p = sCurrent;
        if (p.mNoChain.isEmpty() || targetPkg == null) return false;
        if (callingUid < Process.FIRST_APPLICATION_UID) return false;
        if (UserHandle.getAppId(callingUid) == UserHandle.getAppId(targetUid)) return false;
        if ("com.google.android.c2dm.intent.RECEIVE".equals(action)) return false;
        return p.mNoChain.contains(targetPkg);
    }

    /** A sleeping strict app keeps a partial wakelock only while it is in front or runs an FGS. */
    public static boolean wakeLockBlocked(int appId, int procState) {
        final int[] asleep = sAsleepAppIds;
        return asleep.length != 0
                && procState != ActivityManager.PROCESS_STATE_NONEXISTENT
                && procState > ActivityManager.PROCESS_STATE_BOUND_FOREGROUND_SERVICE
                && Arrays.binarySearch(asleep, appId) >= 0;
    }

    /**
     * Whether a process for a sleeping strict package must not start. An activity start is the
     * owner opening the app, which wakes it.
     */
    public static boolean startBlocked(String pkg, String hostingType, String hostingName) {
        if (sAsleep.isEmpty() || !sAsleep.contains(pkg)) return false;
        if (hostingType == null) return false;
        Set<String> widget = sWidgets.get(pkg);
        if (widget == null && !sWidgetsKnown) widget = sProviders.get(pkg);
        if (widget != null && !isActivity(hostingType)) {
            if (inWidgetWindow(pkg)) return false;
            if (hostingName != null && widget.contains(hostingName)) {
                sWindowEnd.put(pkg, SystemClock.uptimeMillis() + WIDGET_WINDOW_MS);
                final Consumer<String> listener = sOnWidgetWindow;
                if (listener != null) listener.accept(pkg);
                return false;
            }
        }
        switch (hostingType) {
            case "activity":
            case "next-activity":
            case "next-top-activity":
            case "top-activity":
                if (sAsleep.remove(pkg)) {
                    markAwake(pkg);
                }
                return false;
            case "broadcast":
            case "content provider":
            case "started-service":
            case "bound-service":
            case "restart":
                note("start", pkg, hostingType);
                return true;
            default:
                return false;
        }
    }

    private static boolean isActivity(String hostingType) {
        return hostingType.endsWith("activity");
    }

    public static boolean pushBlocked(String pkg, String action) {
        final LelapPolicy p = sCurrent;
        if (p.mPush.isEmpty() && sAsleep.isEmpty()) return false;
        if (!"com.google.android.c2dm.intent.RECEIVE".equals(action)) return false;
        if (!p.mPush.contains(pkg) && !sAsleep.contains(pkg)) return false;
        note("push", pkg, "");
        return true;
    }

    public static boolean jobBlocked(String pkg, String className, String traceTag,
            boolean persisted) {
        final LelapPolicy p = sCurrent;
        if (persisted && !p.mNoBoot.isEmpty() && p.mNoBoot.contains(pkg)
                && !sLaunchedThisBoot.contains(pkg)) {
            note("boot", pkg, "job:" + (traceTag != null ? traceTag : className));
            return true;
        }
        final String[][] rules = p.mJobs;
        if (rules.length == 0) return false;
        for (String[] rule : rules) {
            if (!"*".equals(rule[0]) && !rule[0].equals(pkg)) continue;
            if ((className != null && className.contains(rule[1]))
                    || (traceTag != null && traceTag.contains(rule[1]))) {
                note("job", pkg, traceTag != null ? traceTag : className);
                return true;
            }
        }
        return false;
    }

    /** Records a denial; the same one is kept once per ten minutes. */
    static void note(String kind, String pkg, String detail) {
        final long now = SystemClock.elapsedRealtime();
        final String key = kind + '\t' + pkg + '\t' + detail;
        synchronized (sEventLock) {
            final Long last = sLastEvent.get(key);
            if (last != null && now - last < EVENT_REPEAT_MS) return;
            if (sLastEvent.size() > MAX_EVENTS) sLastEvent.clear();
            sLastEvent.put(key, now);
            if (sEvents.size() >= MAX_EVENTS) sEvents.removeFirst();
            sEvents.addLast(System.currentTimeMillis() + "\t" + key);
        }
    }

    static List<String> events() {
        synchronized (sEventLock) {
            return new ArrayList<>(sEvents);
        }
    }

    static void clearEvents() {
        synchronized (sEventLock) {
            sEvents.clear();
            sLastEvent.clear();
        }
    }

}
