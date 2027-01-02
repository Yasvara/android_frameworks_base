/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.yasvara.nada;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.TaskStackListener;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioSystem;
import android.media.audiofx.AudioEffect;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.ArrayMap;
import android.util.AtomicFile;
import android.util.Base64;
import android.util.Slog;

import com.android.internal.util.DumpUtils;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;

/**
 * Nada processor effects: stores a profile per device class and per app and hands the one in
 * force to the engine in audioserver ({@code AudioSystem.setParameters("nada_*")},
 * frameworks/av/services/nada). The engine owns the settings schema; this service checks keys
 * against it and otherwise treats a profile as text.
 *
 * <p>It is also the one controller of Dolby Atmos: the "dolby.*" keys of the profile in force
 * on the playing device go to the DAP effect, whose processing runs on the audio DSP.
 */
public final class NadaService extends INadaManager.Stub {
    private static final String TAG = "Nada";
    private static final String PERMISSION = "yasvara.permission.MANAGE_SWARA";
    private static final String OFF = "on:0";
    private static final int MAX_SPEC = 4096;
    private static final int MAX_IMPULSE_BYTES = 8 << 20;
    private static final int CHUNK = 24000;

    private static final String DOLBY = Nada.DOLBY;
    private static final String EQ_BYPASS_EXT = "eq.bypass_ext";
    private static final String COOP_PRESET = "coop";
    private static final long DOLBY_PROBE_INTERVAL_MS = 2_000L;
    private static final int MAX_RECOVERY_RETRIES = 5;
    private static final long[] RECOVERY_BACKOFF_MS = {200L, 500L, 1_000L, 2_000L, 4_000L};

    private static final UUID DAP = UUID.fromString("9d4921da-8225-4f29-aefa-39537a04bcaa");
    // Parameter ids of the DAP effect (DAX3).
    private static final int DAP_VALUES = 5;
    private static final int DAP_ENABLE = 0;
    private static final int DAP_PROFILE = 0xA000000;
    private static final int DAP_SET_PROFILE_PARAM = 0x1000000;
    // Schema rows this service adds for Dolby, in the engine's row format. The last column of
    // DOLBY_PARAMS is the DAP profile parameter; 0 is handled by name.
    private static final String DOLBY_GROUP = "g\tdolby\tDolby Atmos\tdsp\tRuns on the audio DSP chip,"
            + " after the processor effects. Music and video only: games and fast audio never reach it.\n";
    private static final String[][] DOLBY_PARAMS = {
            {"dolby.on", "bool\t0\t1\t1\t1\t\tDolby Atmos", "0"},
            {"dolby.profile", "enum\t0\t8\t1\t0\tDynamic,Movie,Music,Custom,Mobility,"
                    + "On the go,Commute,Travel,Voice\tProfile", "0"},
            {"dolby.virtualizer", "bool\t0\t1\t1\t1\t\tSurround virtualiser", "0"},
            {"dolby.dialogue", "bool\t0\t1\t1\t0\t\tDialogue enhancer", "105"},
            {"dolby.dialogue.amount", "num\t0\t16\t1\t6\t\tDialogue amount", "108"},
            {"dolby.bass", "bool\t0\t1\t1\t0\t\tBass enhancer", "111"},
            {"dolby.leveler", "bool\t0\t1\t1\t0\t\tVolume leveller", "103"},
            {"dolby.leveler.amount", "num\t0\t10\t1\t2\t\tLeveller amount", "116"},
            {"dolby.widening", "num\t4\t10\t1\t4\t\tStereo widening", "113"},
    };
    private static final int DAP_HEADPHONE_VIRTUALIZER = 101;
    private static final int DAP_SPEAKER_VIRTUALIZER = 102;
    private static final int DAP_LEVELER = 103;
    private static final int DAP_DIALOGUE = 105;
    private static final int DAP_BASS = 111;
    private static final int DAP_WIDENING = 113;

    private final Context mContext;
    private final Handler mHandler;
    private final Object mLock = new Object();
    private final ArrayMap<String, String> mProfiles = new ArrayMap<>();
    private final ArrayMap<String, String> mPushed = new ArrayMap<>();
    private final AtomicFile mFile =
            new AtomicFile(new File(Environment.getDataSystemDirectory(), "yasvara_nada.json"));
    private final AtomicFile mMetaFile =
            new AtomicFile(new File(Environment.getDataSystemDirectory(), "yasvara_nada_meta.json"));
    private final File mImpulseDir =
            new File(Environment.getDataSystemDirectory(), "yasvara_nada_ir");
    @Nullable
    private Nada.Schema mSchema;
    @Nullable
    private String mTopPackage;
    private String mPushedMmap = "";
    private int mDspCoordMode = Nada.DSP_COORD_COOP;
    private String mUserDolbyPreset = "";

    private volatile boolean mDolbyAvailable;
    private volatile long mLastDolbyProbeMs;
    private volatile String mDolbyApplied = "";

    // Handler thread only.
    @Nullable
    private AudioEffect mDap;
    private boolean mCoopActive;
    private boolean mBypassExtActive;
    private boolean mHwDspKvSupported;
    private int mRecoveryAttempt;
    private final Runnable mRecoveryRunnable = this::recoverAfterAudioServerUp;

    public NadaService(@NonNull Context context) {
        mContext = context;
        final HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mHandler = new Handler(thread.getLooper());
        // Load persisted profiles and coordination metadata synchronously before the service
        // is published to ServiceManager so early clients never observe uninitialized defaults.
        load();
        mHandler.post(this::initWhenAudioReady);
    }

    private void initWhenAudioReady() {
        // The audio service comes up after this one is published.
        if (mContext.getSystemService(AudioManager.class) == null
                || android.os.ServiceManager.checkService(Context.AUDIO_SERVICE) == null) {
            mHandler.postDelayed(this::initWhenAudioReady, 500);
            return;
        }
        try {
            final AudioManager am = mContext.getSystemService(AudioManager.class);
            // Own instance: AudioManager allows only one AudioServerStateCallback per instance.
            new AudioManager(mContext).setAudioServerStateCallback(mHandler::post,
                    new AudioManager.AudioServerStateCallback() {
                        @Override
                        public void onAudioServerDown() {
                            Slog.w(TAG, "audioserver down; resetting DSP session state");
                            mHandler.removeCallbacks(mRecoveryRunnable);
                            mRecoveryAttempt = 0;
                            resetAudioSessionState();
                        }

                        @Override
                        public void onAudioServerUp() {
                            // audioserver starts with every profile off and no impulse responses.
                            Slog.i(TAG, "audioserver up; recovering persisted DSP state");
                            mHandler.removeCallbacks(mRecoveryRunnable);
                            mRecoveryAttempt = 0;
                            resetAudioSessionState();
                            recoverAfterAudioServerUp();
                        }
                    });
            ActivityTaskManager.getService().registerTaskStackListener(new TaskStackListener() {
                @Override
                public void onTaskStackChanged() {
                    mHandler.post(NadaService.this::updateTop);
                }
            });
            am.registerAudioDeviceCallback(new AudioDeviceCallback() {
                @Override
                public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                    mHandler.postDelayed(NadaService.this::push, 300);
                }

                @Override
                public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                    mHandler.postDelayed(NadaService.this::push, 300);
                }
            }, mHandler);
            uploadAllImpulses();
            updateTop();
            push();
        } catch (RuntimeException | RemoteException e) {
            Slog.e(TAG, "init failed; audio plays unprocessed", e);
        }
    }

    private void resetAudioSessionState() {
        synchronized (mLock) {
            mPushed.clear();
            mPushedMmap = "";
            mSchema = null;
        }
        releaseDap();
        mCoopActive = false;
        mBypassExtActive = false;
        mDolbyAvailable = false;
        mLastDolbyProbeMs = 0L;
    }

    private void recoverAfterAudioServerUp() {
        uploadAllImpulses();
        final boolean ok = pushInternal();
        final String schema = AudioSystem.getParameters("nada_schema");
        final boolean ready = ok && schema != null && !schema.isEmpty();
        if (ready) {
            mRecoveryAttempt = 0;
            return;
        }
        if (mRecoveryAttempt < MAX_RECOVERY_RETRIES) {
            final long delay = RECOVERY_BACKOFF_MS[
                    Math.min(mRecoveryAttempt, RECOVERY_BACKOFF_MS.length - 1)];
            mRecoveryAttempt++;
            Slog.w(TAG, "audioserver recovery attempt " + mRecoveryAttempt + "/"
                    + MAX_RECOVERY_RETRIES + " incomplete; retrying in " + delay + "ms");
            synchronized (mLock) {
                mPushed.clear();
                mPushedMmap = "";
            }
            mDolbyApplied = "";
            mDolbyAvailable = false;
            mLastDolbyProbeMs = 0L;
            mHandler.postDelayed(mRecoveryRunnable, delay);
        } else {
            Slog.e(TAG, "audioserver recovery exhausted after " + MAX_RECOVERY_RETRIES + " attempts");
            mRecoveryAttempt = 0;
        }
    }

    private static int clampCoordMode(int mode) {
        return Math.max(Nada.DSP_COORD_OFF, Math.min(Nada.DSP_COORD_EXCLUSIVE, mode));
    }

    private void load() {
        try (InputStream in = mFile.openRead()) {
            final JSONObject o = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            synchronized (mLock) {
                for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                    final String scope = it.next();
                    mProfiles.put(scope, o.getString(scope));
                }
            }
        } catch (IOException | org.json.JSONException e) {
            // No file yet, or an unreadable one: start with no profiles.
        }
        try (InputStream in = mMetaFile.openRead()) {
            final JSONObject meta = new JSONObject(
                    new String(in.readAllBytes(), StandardCharsets.UTF_8));
            final int mode = clampCoordMode(meta.optInt("dsp_coord_mode", Nada.DSP_COORD_COOP));
            final String preset = meta.optString("user_dolby_preset", "");
            synchronized (mLock) {
                mDspCoordMode = mode;
                mUserDolbyPreset = preset != null ? preset : "";
            }
        } catch (IOException | org.json.JSONException e) {
            // No metadata file yet, or an unreadable one: keep defaults.
        }
    }

    private void saveLocked() {
        FileOutputStream out = null;
        try {
            out = mFile.startWrite();
            out.write(new JSONObject(mProfiles).toString().getBytes(StandardCharsets.UTF_8));
            mFile.finishWrite(out);
        } catch (IOException e) {
            mFile.failWrite(out);
            Slog.w(TAG, "profiles not saved", e);
        }
    }

    private void saveMetaLocked() {
        FileOutputStream out = null;
        try {
            final JSONObject o = new JSONObject();
            o.put("dsp_coord_mode", mDspCoordMode);
            o.put("user_dolby_preset", mUserDolbyPreset != null ? mUserDolbyPreset : "");
            out = mMetaFile.startWrite();
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            mMetaFile.finishWrite(out);
        } catch (IOException | org.json.JSONException e) {
            mMetaFile.failWrite(out);
            Slog.w(TAG, "coordination metadata not saved", e);
        }
    }

    private void updateTop() {
        String top = null;
        try {
            final ActivityTaskManager.RootTaskInfo info =
                    ActivityTaskManager.getService().getFocusedRootTaskInfo();
            if (info != null && info.topActivity != null) top = info.topActivity.getPackageName();
        } catch (RemoteException e) {
            // system_server local call
        }
        synchronized (mLock) {
            if (java.util.Objects.equals(top, mTopPackage)) return;
            mTopPackage = top;
        }
        push();
    }

    // Sends each device class the profile in force and coordinates HW-DSP/Dolby on mHandler.
    private void push() {
        if (Thread.currentThread() != mHandler.getLooper().getThread()) {
            mHandler.post(this::push);
            return;
        }
        pushInternal();
    }

    private boolean pushInternal() {
        final String route = currentRoute();
        final boolean hasHw = dolbyAvailable();
        final int mode;
        final String activeSpec;
        final Map<String, String> activeDolby;
        synchronized (mLock) {
            mode = mDspCoordMode;
            final String app = mTopPackage == null ? null : mProfiles.get(Nada.SCOPE_APP + mTopPackage);
            activeSpec = app != null ? app : mProfiles.getOrDefault(route, OFF);
            activeDolby = dolbyMapLocked(route);
        }

        final boolean wantNadaOn = isNadaOn(activeSpec);
        final boolean wantDolbyOn = hasHw && isDolbyOn(activeDolby);
        final boolean wantCoop = hasHw && mode == Nada.DSP_COORD_COOP && wantDolbyOn && wantNadaOn;
        final boolean wantBypassExt = hasHw && mode == Nada.DSP_COORD_EXCLUSIVE && wantDolbyOn;

        boolean dolbyOk = true;
        if (!mCoopActive && wantCoop) {
            // Entering COOP: save user preset -> set Dolby to coop FIRST -> clear eq.bypass_ext / push NadaDSP.
            captureUserDolbyPreset(activeDolby);
            dolbyOk = applyDolby(route, activeDolby, true, true);
            mCoopActive = dolbyOk;
            mBypassExtActive = false;
            pushNadaParameters(hasHw, mode, false);
        } else if (mCoopActive && !wantCoop) {
            // Leaving COOP: disable or bypass NadaDSP FIRST -> restore user Dolby preset.
            if (wantBypassExt) {
                pushNadaParameters(hasHw, mode, true);
                mBypassExtActive = true;
            } else if (!wantNadaOn) {
                pushNadaRouteOverride(route, activeSpec, true, false);
                mBypassExtActive = false;
            } else {
                // Switching COOP -> OFF while both remain active: momentarily bypass EQ during preset restore.
                pushNadaRouteOverride(route, activeSpec, false, true);
            }
            mDolbyApplied = "";
            dolbyOk = applyDolby(route, activeDolby, false, wantDolbyOn);
            mCoopActive = false;
            if (!wantBypassExt) {
                pushNadaParameters(hasHw, mode, false);
                mBypassExtActive = false;
            }
        } else if (!mBypassExtActive && wantBypassExt) {
            // Entering EXCLUSIVE with Dolby ON: send eq.bypass_ext:1 to NadaDSP FIRST -> turn Dolby ON.
            pushNadaParameters(hasHw, mode, false);
            mBypassExtActive = true;
            mDolbyApplied = "";
            dolbyOk = applyDolby(route, activeDolby, false, true);
        } else if (mBypassExtActive && !wantBypassExt) {
            // Leaving EXCLUSIVE: turn Dolby OFF (or restore user mode) FIRST -> clear eq.bypass_ext:0 on NadaDSP.
            mDolbyApplied = "";
            dolbyOk = applyDolby(route, activeDolby, false, wantDolbyOn);
            mBypassExtActive = false;
            pushNadaParameters(hasHw, mode, false);
        } else {
            // Steady state (including OFF mode or parameter updates within the same coordination state).
            pushNadaParameters(hasHw, mode, false);
            if (hasHw) {
                if (wantCoop) {
                    captureUserDolbyPreset(activeDolby);
                }
                dolbyOk = applyDolby(route, activeDolby, wantCoop, wantDolbyOn);
            }
        }
        return dolbyOk;
    }

    private void pushNadaRouteOverride(String route, String spec, boolean forceEqOff, boolean forceBypassExt) {
        final Map<String, String> v = Nada.decode(spec);
        v.keySet().removeIf(k -> k.startsWith(DOLBY));
        if (forceEqOff) {
            v.put("eq.on", "0");
        }
        v.put(EQ_BYPASS_EXT, forceBypassExt ? "1" : "0");
        final String eng = Nada.encode(v);
        synchronized (mLock) {
            mPushed.put(route, eng);
        }
        AudioSystem.setParameters("nada_cfg=" + route + "|" + eng);
    }

    private void pushNadaParameters(boolean hasHw, int mode, boolean forceCurrentRouteBypass) {
        final List<String> out = new ArrayList<>();
        final String activeRoute = currentRoute();
        String mmap;
        synchronized (mLock) {
            final String app = mTopPackage == null ? null : mProfiles.get(Nada.SCOPE_APP + mTopPackage);
            for (String r : Nada.ROUTES) {
                final String spec = app != null ? app : mProfiles.getOrDefault(r, OFF);
                final boolean routeBypass = (forceCurrentRouteBypass && r.equals(activeRoute))
                        || (hasHw && mode == Nada.DSP_COORD_EXCLUSIVE
                                && isDolbyOn(dolbyMapLocked(r)));
                final String eng = engineSpec(spec, routeBypass);
                if (!eng.equals(mPushed.get(r))) {
                    mPushed.put(r, eng);
                    out.add("nada_cfg=" + r + "|" + eng);
                }
            }
            // An app with its own profile must reach a mixer, so it gets no MMAP stream.
            final StringBuilder uids = new StringBuilder();
            final PackageManager pm = mContext.getPackageManager();
            for (int i = 0; i < mProfiles.size(); i++) {
                final String scope = mProfiles.keyAt(i);
                if (!scope.startsWith(Nada.SCOPE_APP)) continue;
                try {
                    final int uid = pm.getPackageUidAsUser(scope.substring(Nada.SCOPE_APP.length()),
                            ActivityManager.getCurrentUser());
                    if (uids.length() > 0) uids.append(',');
                    uids.append(uid);
                } catch (PackageManager.NameNotFoundException e) {
                    // Uninstalled; its profile waits for a reinstall.
                }
            }
            mmap = uids.toString();
            if (mmap.equals(mPushedMmap)) mmap = null;
            else mPushedMmap = mmap;
        }
        for (String kv : out) AudioSystem.setParameters(kv);
        if (mmap != null) AudioSystem.setParameters("nada_mmap=" + mmap);
    }

    // The engine does not know the Dolby keys; coordination injects eq.bypass_ext.
    private static String engineSpec(String spec, boolean bypassExt) {
        final Map<String, String> v = Nada.decode(spec);
        v.keySet().removeIf(k -> k.startsWith(DOLBY));
        v.put(EQ_BYPASS_EXT, bypassExt ? "1" : "0");
        return Nada.encode(v);
    }

    private static boolean isNadaOn(@Nullable String spec) {
        if (spec == null || spec.isEmpty()) return false;
        final String on = Nada.decode(spec).get(Nada.MASTER);
        return on != null && !on.isEmpty() && !"0".equals(on) && !"0.0".equals(on)
                && !"false".equalsIgnoreCase(on);
    }

    private static boolean isDolbyOn(@NonNull Map<String, String> dolbyParams) {
        final String on = dolbyParams.get("dolby.on");
        return on == null || (!"0".equals(on) && !"0.0".equals(on) && !"false".equalsIgnoreCase(on));
    }

    private Map<String, String> dolbyMapLocked(String route) {
        final Map<String, String> v = Nada.decode(mProfiles.getOrDefault(route, ""));
        if (mTopPackage != null) {
            Nada.decode(mProfiles.get(Nada.SCOPE_APP + mTopPackage)).forEach((k, x) -> {
                if (k.startsWith(DOLBY)) v.put(k, x);
            });
        }
        v.keySet().removeIf(k -> !k.startsWith(DOLBY));
        return v;
    }

    private void captureUserDolbyPreset(@NonNull Map<String, String> dolbyParams) {
        String candidate = dolbyParams.get("dolby.profile");
        if (candidate != null && COOP_PRESET.equalsIgnoreCase(candidate.trim())) {
            candidate = null;
        }
        if (candidate == null || candidate.isEmpty()) {
            synchronized (mLock) {
                if (mUserDolbyPreset != null && !mUserDolbyPreset.isEmpty()
                        && !COOP_PRESET.equalsIgnoreCase(mUserDolbyPreset)) {
                    return;
                }
            }
            if (mDap != null && !mHwDspKvSupported) {
                try {
                    candidate = String.valueOf(dapProfile());
                } catch (RuntimeException e) {
                    candidate = "0";
                }
            } else {
                candidate = "0";
            }
        }
        synchronized (mLock) {
            if (!candidate.equals(mUserDolbyPreset)) {
                mUserDolbyPreset = candidate;
                saveMetaLocked();
            }
        }
    }

    private static String mapToHwDspPresetName(@Nullable String preset) {
        if (preset == null || preset.isEmpty()) return "dynamic";
        final String p = preset.trim().toLowerCase(Locale.ROOT);
        return switch (p) {
            case "0", "dynamic" -> "dynamic";
            case "1", "movie", "cinema" -> "movie";
            case "2", "music" -> "music";
            case "3", "custom" -> "custom";
            case "8", "voice" -> "voice";
            case COOP_PRESET -> COOP_PRESET;
            case "full", "flat" -> p;
            default -> {
                try {
                    yield switch (Math.round(Float.parseFloat(p))) {
                        case 1 -> "movie";
                        case 2 -> "music";
                        case 3 -> "custom";
                        case 8 -> "voice";
                        default -> "dynamic";
                    };
                } catch (NumberFormatException e) {
                    yield "dynamic";
                }
            }
        };
    }

    private static void appendHwDspBool(StringBuilder sb, String kvKey, @Nullable String raw) {
        if (raw == null || raw.isEmpty()) return;
        final String s = raw.trim();
        final int val;
        if ("false".equalsIgnoreCase(s)) {
            val = 0;
        } else if ("true".equalsIgnoreCase(s)) {
            val = 1;
        } else {
            try {
                val = Math.round(Float.parseFloat(s)) != 0 ? 1 : 0;
            } catch (NumberFormatException e) {
                return;
            }
        }
        sb.append(';').append(kvKey).append('=').append(val);
    }

    private static void appendHwDspInt(StringBuilder sb, String kvKey, @Nullable String raw) {
        if (raw == null || raw.isEmpty()) return;
        try {
            final int val = Math.round(Float.parseFloat(raw.trim()));
            sb.append(';').append(kvKey).append('=').append(val);
        } catch (NumberFormatException ignored) {
            // Skip malformed numeric parameter.
        }
    }

    private static String buildHwDspKv(@Nullable String targetPreset,
            @NonNull Map<String, String> v) {
        final StringBuilder sb = new StringBuilder(96);
        sb.append("preset=").append(mapToHwDspPresetName(targetPreset));
        appendHwDspBool(sb, "dvle", v.get("dolby.leveler"));
        appendHwDspInt(sb, "dvla", v.get("dolby.leveler.amount"));
        appendHwDspBool(sb, "deon", v.get("dolby.dialogue"));
        appendHwDspInt(sb, "dea", v.get("dolby.dialogue.amount"));
        appendHwDspBool(sb, "beon", v.get("dolby.bass"));
        appendHwDspBool(sb, "svon", v.get("dolby.virtualizer"));
        appendHwDspBool(sb, "ieon", v.get("dolby.ieq"));
        return sb.toString();
    }

    private static int parseDapProfileIndex(@Nullable String preset, int fallback) {
        if (preset == null || preset.isEmpty()) return fallback;
        try {
            return Math.max(0, Math.min(8, Math.round(Float.parseFloat(preset.trim()))));
        } catch (NumberFormatException e) {
            return switch (preset.trim().toLowerCase(Locale.ROOT)) {
                case "cinema", "movie" -> 1;
                case "music" -> 2;
                case "custom" -> 3;
                case "voice" -> 8;
                default -> fallback;
            };
        }
    }

    private boolean dolbyAvailable() {
        if (mDolbyAvailable) return true;
        final long now = SystemClock.elapsedRealtime();
        if (mLastDolbyProbeMs != 0L && now - mLastDolbyProbeMs < DOLBY_PROBE_INTERVAL_MS) {
            return false;
        }
        mLastDolbyProbeMs = now;
        boolean found = false;
        try {
            final AudioEffect.Descriptor[] all = AudioEffect.queryEffects();
            if (all != null) {
                for (AudioEffect.Descriptor d : all) {
                    if (DAP.equals(d.uuid) || DAP.equals(d.type)) {
                        found = true;
                        break;
                    }
                }
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "effect query failed", e);
        }
        if (found) {
            mDolbyAvailable = true;
        }
        return found;
    }

    private void releaseDap() {
        if (mDap != null) mDap.release();
        mDap = null;
        mDolbyApplied = "";
    }

    private static byte[] dapWords(int... words) {
        final ByteBuffer b = ByteBuffer.allocate(words.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int w : words) b.putInt(w);
        return b.array();
    }

    private void dapSet(int... words) {
        final int status = mDap.setParameter(DAP_VALUES, dapWords(words));
        if (status != AudioEffect.SUCCESS) throw new IllegalStateException("DAP status " + status);
    }

    private int dapSetKv(@NonNull String kv) {
        return mDap.setParameter(DAP_VALUES, kv.getBytes(StandardCharsets.UTF_8));
    }

    private void setDapEnable(boolean on) {
        if (mHwDspKvSupported) {
            final int st = dapSetKv("enable=" + (on ? "1" : "0"));
            if (st != AudioEffect.SUCCESS) throw new IllegalStateException("HW-DSP status " + st);
            mDap.setEnabled(on);
            return;
        }
        final int st = mDap.setParameter(DAP_VALUES, dapWords(DAP_ENABLE, 1, on ? 1 : 0));
        if (st == AudioEffect.SUCCESS) {
            mDap.setEnabled(on);
            return;
        }
        final int kvSt = dapSetKv("enable=" + (on ? "1" : "0"));
        if (kvSt == AudioEffect.SUCCESS) {
            mHwDspKvSupported = true;
            mDap.setEnabled(on);
            return;
        }
        throw new IllegalStateException("DAP status " + st);
    }

    private int dapProfile() {
        final byte[] buf = new byte[12];
        mDap.getParameter(DAP_VALUES + DAP_PROFILE, buf);
        return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    // Sends the Dolby keys in force on the playing device to the DAP effect: the device's,
    // then the front app's over them. A key neither sets keeps the value of the Dolby tuning.
    private boolean applyDolby(String route, Map<String, String> v, boolean coop, boolean on) {
        if (!dolbyAvailable()) return true;
        final String savedPreset;
        synchronized (mLock) {
            savedPreset = mUserDolbyPreset;
        }
        final String want = route + "|" + (on ? "1" : "0") + "|" + (coop ? "coop" : "user:" + savedPreset)
                + "|" + Nada.encode(v);
        if (want.equals(mDolbyApplied)) return true;
        try {
            if (mDap == null) {
                mDap = new AudioEffect(AudioEffect.EFFECT_TYPE_NULL, DAP, 100, 0);
            }
            setDapEnable(on);
            if (on) {
                if (coop) {
                    if (mHwDspKvSupported) {
                        final int st = dapSetKv("preset=" + COOP_PRESET);
                        if (st != AudioEffect.SUCCESS) {
                            throw new IllegalStateException("HW-DSP coop status " + st);
                        }
                    } else if (dapSetKv("preset=" + COOP_PRESET) == AudioEffect.SUCCESS) {
                        mHwDspKvSupported = true;
                    } else {
                        final int profile = dapProfile();
                        dapSet(DAP_SET_PROFILE_PARAM, 2, profile, DAP_SPEAKER_VIRTUALIZER, 0);
                        dapSet(DAP_SET_PROFILE_PARAM, 2, profile, DAP_HEADPHONE_VIRTUALIZER, 0);
                        dapSet(DAP_SET_PROFILE_PARAM, 2, profile, DAP_DIALOGUE, 0);
                        dapSet(DAP_SET_PROFILE_PARAM, 2, profile, DAP_BASS, 0);
                        dapSet(DAP_SET_PROFILE_PARAM, 2, profile, DAP_LEVELER, 0);
                        dapSet(DAP_SET_PROFILE_PARAM, 2, profile, DAP_WIDENING, 4);
                    }
                } else if (mHwDspKvSupported) {
                    final String targetPreset = v.containsKey("dolby.profile")
                            ? v.get("dolby.profile") : savedPreset;
                    final int st = dapSetKv(buildHwDspKv(targetPreset, v));
                    if (st != AudioEffect.SUCCESS) {
                        throw new IllegalStateException("HW-DSP restore status " + st);
                    }
                } else {
                    final String targetProfile = v.containsKey("dolby.profile")
                            ? v.get("dolby.profile") : savedPreset;
                    if (targetProfile != null && !targetProfile.isEmpty()) {
                        dapSet(DAP_PROFILE, 1, parseDapProfileIndex(targetProfile, 0));
                    }
                    final int profile = dapProfile();
                    for (String[] row : DOLBY_PARAMS) {
                        final String value = v.get(row[0]);
                        int id = Integer.parseInt(row[2]);
                        if (row[0].equals("dolby.virtualizer")) {
                            id = route.equals("spk") ? DAP_SPEAKER_VIRTUALIZER : DAP_HEADPHONE_VIRTUALIZER;
                        }
                        if (value == null || id == 0) continue;
                        dapSet(DAP_SET_PROFILE_PARAM, 2, profile, id, Math.round(Float.parseFloat(value)));
                    }
                }
            }
            mDolbyApplied = want;
            return true;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Dolby not applied", e);
            releaseDap();
            return false;
        }
    }

    private Nada.Schema schema() {
        synchronized (mLock) {
            if (mSchema == null || mSchema.params.isEmpty()) {
                mSchema = Nada.Schema.parse(schemaText());
            }
            return mSchema;
        }
    }

    private void enforce() {
        mContext.enforceCallingOrSelfPermission(PERMISSION, TAG);
    }

    private static String checkScope(String scope) {
        if (scope != null) {
            for (String r : Nada.ROUTES) if (r.equals(scope)) return scope;
            if (scope.startsWith(Nada.SCOPE_APP) && scope.length() > Nada.SCOPE_APP.length()
                    && scope.length() < 256 && scope.matches("app:[A-Za-z0-9_.]+")) {
                return scope;
            }
        }
        throw new IllegalArgumentException("bad scope " + scope);
    }

    private static String checkName(String name) {
        if (name == null || !name.matches("[A-Za-z0-9_.-]{1,64}") || name.startsWith(".")) {
            throw new IllegalArgumentException("bad name " + name);
        }
        return name;
    }

    // The engine's rows, then the Dolby rows where the phone has the effect.
    private String schemaText() {
        final StringBuilder b = new StringBuilder(AudioSystem.getParameters("nada_schema"));
        if (dolbyAvailable()) {
            b.append(DOLBY_GROUP);
            for (String[] row : DOLBY_PARAMS) {
                final String[] f = row[1].split("\t", -1);
                // key, group, then type, min, max, step, default, unit, title
                b.append("p\t").append(row[0]).append("\tdolby\t").append(String.join("\t", f))
                        .append('\n');
            }
        }
        return b.toString();
    }

    @Override
    public String getSchema() {
        enforce();
        return schemaText();
    }

    @Override
    public String getProfile(String scope) {
        enforce();
        synchronized (mLock) {
            return mProfiles.getOrDefault(checkScope(scope), "");
        }
    }

    @Override
    public void setProfile(String scope, String spec) {
        enforce();
        checkScope(scope);
        if (spec == null || spec.length() > MAX_SPEC || spec.matches("(?s).*[;=\\n\\r\\t].*")) {
            throw new IllegalArgumentException("bad profile");
        }
        final Nada.Schema schema = schema();
        for (String key : Nada.decode(spec).keySet()) {
            if (!schema.params.containsKey(key)) {
                throw new IllegalArgumentException("unknown setting " + key);
            }
        }
        synchronized (mLock) {
            mProfiles.put(scope, spec);
            saveLocked();
        }
        mHandler.post(this::push);
    }

    @Override
    public void clearProfile(String scope) {
        enforce();
        synchronized (mLock) {
            if (mProfiles.remove(checkScope(scope)) == null) return;
            saveLocked();
        }
        mHandler.post(this::push);
    }

    @Override
    public int getDspCoordMode() {
        enforce();
        synchronized (mLock) {
            return mDspCoordMode;
        }
    }

    @Override
    public void setDspCoordMode(int mode) {
        enforce();
        final int clamped = clampCoordMode(mode);
        synchronized (mLock) {
            if (mDspCoordMode == clamped) return;
            mDspCoordMode = clamped;
            saveMetaLocked();
        }
        mHandler.post(this::push);
    }

    @Override
    public String getRoute() {
        enforce();
        return currentRoute();
    }

    private String currentRoute() {
        final AudioManager am = mContext.getSystemService(AudioManager.class);
        if (am == null) return "spk";
        final List<AudioDeviceAttributes> devs = am.getDevicesForAttributes(
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
        if (devs == null || devs.isEmpty()) return "spk";
        return switch (devs.get(0).getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "spk";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_LINE_ANALOG -> "wired";
            case AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_DOCK -> "usb";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST,
                    AudioDeviceInfo.TYPE_HEARING_AID -> "bt";
            default -> "other";
        };
    }

    private String computeCoordStateLocked(String route, boolean hwAvailable) {
        if (!hwAvailable) return "no_hw";
        if (mDspCoordMode == Nada.DSP_COORD_OFF) return "off";
        final String app = mTopPackage == null ? null : mProfiles.get(Nada.SCOPE_APP + mTopPackage);
        final String activeSpec = app != null ? app : mProfiles.getOrDefault(route, OFF);
        final Map<String, String> dolbyMap = dolbyMapLocked(route);
        final boolean dolbyOn = isDolbyOn(dolbyMap);
        final boolean nadaOn = isNadaOn(activeSpec);
        if (mDspCoordMode == Nada.DSP_COORD_COOP) {
            return (dolbyOn && nadaOn) ? "coop_active" : "coop_idle";
        }
        return dolbyOn ? "exclusive_hw" : "exclusive_sw";
    }

    @Override
    public String getState() {
        enforce();
        final String route = currentRoute();
        final boolean hwAvailable = dolbyAvailable();
        final String top;
        final int mode;
        final String coordState;
        synchronized (mLock) {
            top = mTopPackage != null && mProfiles.containsKey(Nada.SCOPE_APP + mTopPackage)
                    ? mTopPackage : "";
            mode = mDspCoordMode;
            coordState = computeCoordStateLocked(route, hwAvailable);
        }
        final String dump = AudioSystem.getParameters("nada_dump");
        final StringBuilder sb = new StringBuilder();
        if (dump != null && !dump.isEmpty()) {
            sb.append(dump);
            if (dump.charAt(dump.length() - 1) != '\n') sb.append('\n');
        }
        sb.append("app_profile ").append(top).append('\n');
        sb.append("dsp_coord_mode=").append(mode).append('\n');
        sb.append("dsp_coord_state=").append(coordState).append('\n');
        return sb.toString();
    }

    private File impulseFile(String name, int rate, int channels) {
        return new File(mImpulseDir, name + "@" + rate + "@" + channels);
    }

    @Override
    public void putImpulse(String name, int rate, int channels, ParcelFileDescriptor data) {
        enforce();
        checkName(name);
        if (name.contains("@") || rate < 8000 || rate > 384000
                || (channels != 1 && channels != 2 && channels != 4) || data == null) {
            throw new IllegalArgumentException("bad impulse response");
        }
        final byte[] bytes;
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(data)) {
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            final byte[] chunk = new byte[65536];
            for (int n; (n = in.read(chunk)) > 0; ) {
                if (buf.size() + n > MAX_IMPULSE_BYTES) throw new IllegalArgumentException("too long");
                buf.write(chunk, 0, n);
            }
            bytes = buf.toByteArray();
        } catch (IOException e) {
            throw new IllegalArgumentException("unreadable", e);
        }
        if (bytes.length == 0 || bytes.length % (4 * channels) != 0) {
            throw new IllegalArgumentException("bad length");
        }
        removeImpulseFiles(name);
        mImpulseDir.mkdirs();
        try {
            Files.write(impulseFile(name, rate, channels).toPath(), bytes);
        } catch (IOException e) {
            throw new IllegalStateException("not stored", e);
        }
        mHandler.post(() -> {
            upload(name, rate, channels, bytes);
            synchronized (mLock) {
                mPushed.clear();
            }
            push();
        });
    }

    // The engine checks the count, the checksum and that every sample is finite before use.
    private static void upload(String name, int rate, int channels, byte[] bytes) {
        final CRC32 crc = new CRC32();
        crc.update(bytes);
        AudioSystem.setParameters(String.format("nada_ir=%s,%d,%d,%d,%08x", name, rate, channels,
                bytes.length / 4 / channels, crc.getValue()));
        for (int off = 0; off < bytes.length; off += CHUNK) {
            final int n = Math.min(CHUNK, bytes.length - off);
            AudioSystem.setParameters("nada_ird=" + name + "," + off / 4 + ","
                    + Base64.encodeToString(bytes, off, n, Base64.NO_WRAP));
        }
        AudioSystem.setParameters("nada_ire=" + name);
    }

    private void uploadAllImpulses() {
        final File[] files = mImpulseDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            final String[] p = f.getName().split("@");
            if (p.length != 3) continue;
            try {
                upload(p[0], Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                        Files.readAllBytes(f.toPath()));
            } catch (IOException | NumberFormatException e) {
                Slog.w(TAG, "impulse response " + f.getName() + " skipped", e);
            }
        }
    }

    private void removeImpulseFiles(String name) {
        final File[] files = mImpulseDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.getName().startsWith(name + "@")) f.delete();
        }
    }

    @Override
    public String[] listImpulses() {
        enforce();
        final List<String> names = new ArrayList<>();
        final File[] files = mImpulseDir.listFiles();
        if (files != null) {
            for (File f : files) names.add(f.getName().split("@")[0]);
        }
        return names.toArray(new String[0]);
    }

    @Override
    public void removeImpulse(String name) {
        enforce();
        removeImpulseFiles(checkName(name));
        mHandler.post(() -> AudioSystem.setParameters("nada_irx=" + name));
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
        if (!DumpUtils.checkDumpPermission(mContext, TAG, pw)) return;
        final String route = currentRoute();
        final boolean hwAvailable = dolbyAvailable();
        synchronized (mLock) {
            pw.println("front app: " + mTopPackage);
            pw.println("dolby: " + mDolbyApplied);
            pw.println("dsp_coord_mode: " + mDspCoordMode);
            pw.println("dsp_coord_state: " + computeCoordStateLocked(route, hwAvailable));
            pw.println("user_dolby_preset: " + mUserDolbyPreset);
            for (Map.Entry<String, String> e : mProfiles.entrySet()) {
                pw.println("profile " + e.getKey() + " " + e.getValue());
            }
        }
        pw.print(AudioSystem.getParameters("nada_dump"));
    }
}
