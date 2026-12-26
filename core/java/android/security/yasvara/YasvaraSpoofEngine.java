/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package android.security.yasvara;

import android.annotation.Hide;
import android.app.ActivityManager;
import android.app.ActivityThread;
import android.app.Application;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.FeatureInfo;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Parcel;
import android.os.Process;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.system.Os;
import android.system.StructUtsname;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.security.Key;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified spoof engine for Yasvara.
 *
 * <p>Single hook point: {@link android.app.Instrumentation#newApplication} calls
 * {@link #apply(Context)} once per app process, before {@code Application.onCreate}.
 * Precedence per process:
 * <ol>
 *   <li>Per-app profile from {@link YasvaraSpoofProfiles} (Netflix / games).</li>
 *   <li>Feature rule: Photos unlimited (Pixel XL marlin), Snapchat (Pixel XL).</li>
 *   <li>Integrity rule: GMS / Play Store get the PIF config (full spoof).</li>
 *   <li>Otherwise: preserve the device's build fields.</li>
 * </ol>
 *
 * <p>Spoof mode ({@code yasvara_spoof_mode}): 0 = auto (full for GMS/Photos/Snap,
 * model-only for media+games to protect Widevine L1), 1 = full everywhere,
 * 2 = model-only everywhere. Camera packages are always exempt.
 */
@Hide
public final class YasvaraSpoofEngine {
    private static final String TAG = "YasvaraSpoof";

    // Settings.Secure keys & package names sourced from Rust-generated YasvaraIntegrityContract.
    static final String KEY_PIF_ENABLED = YasvaraIntegrityContract.SECURE_PIF_ENABLED;
    static final String KEY_PIF_CONFIG = YasvaraIntegrityContract.SECURE_PIF_CONFIG;
    static final String KEY_SPOOF_MODE = YasvaraIntegrityContract.SECURE_SPOOF_MODE;
    static final String KEY_PHOTOS_SPOOF = YasvaraIntegrityContract.SECURE_PHOTOS_SPOOF;
    static final String KEY_SNAP_SPOOF = YasvaraIntegrityContract.SECURE_SNAP_SPOOF;
    static final String KEY_KEYBOX_STAMP = YasvaraIntegrityContract.SECURE_KEYBOX_STAMP;
    static final String KEY_RKP_MANUFACTURER = YasvaraIntegrityContract.SECURE_RKP_MANUFACTURER;
    static final String KEY_PATCH_OVERRIDE = YasvaraIntegrityContract.SECURE_TRICKY_PATCH_OVERRIDE;
    /** Neutral Settings.Secure key storing per-package risk/DFP cache reset epochs ("pkg=ms,..."). */
    public static final String KEY_RISK_CACHE_RESET = YasvaraRiskCacheReset.KEY_RISK_CACHE_RESET;
    private static final String DG_STAMP_FILE = ".yasvara_dg_stamp";
    private static final String DG_STAMP_LOCK_FILE = ".yasvara_dg_stamp.lock";

    /** 0 = auto, 1 = full fingerprint, 2 = model-only (Widevine-safe). */
    static final int MODE_AUTO = 0;
    static final int MODE_FULL = 1;
    static final int MODE_MODEL_ONLY = 2;

    public static final String PKG_GMS = YasvaraIntegrityContract.PKG_GMS;
    public static final String PKG_GSF = YasvaraIntegrityContract.PKG_GSF;
    private static final String PROC_GMS_UNSTABLE = YasvaraIntegrityContract.PROC_GMS_UNSTABLE;
    public static final String PKG_VENDING = YasvaraIntegrityContract.PKG_VENDING;
    private static final String PKG_PHOTOS = YasvaraIntegrityContract.PKG_PHOTOS;
    private static final String PKG_SNAPCHAT = YasvaraIntegrityContract.PKG_SNAPCHAT;
    private static final String PKG_SI = YasvaraIntegrityContract.PKG_SI;
    private static final String PKG_RKPD = YasvaraIntegrityContract.PKG_RKPD;

    private static final String[] CAMERA_EXEMPT_PREFIX =
            YasvaraIntegrityContract.CAMERA_EXEMPT_PREFIXES;

    /** Fields safe for model-only spoofing (keeps native FINGERPRINT -> Widevine L1). */
    private static final String[] MODEL_ONLY_KEYS = {
        "BRAND", "MANUFACTURER", "MODEL", "PRODUCT", "DEVICE",
    };

    /** Full PIF field set applied to DroidGuard / Play Store. */
    private static final String[] FULL_KEYS = {
        "BRAND", "DEVICE", "FINGERPRINT", "ID", "MANUFACTURER",
        "MODEL", "PRODUCT", "SECURITY_PATCH", "DEVICE_INITIAL_SDK_INT",
        "TYPE", "TAGS", "RELEASE", "INCREMENTAL",
    };

    /** Fields that live in {@link Build.VERSION} rather than {@link Build}. */
    private static final String[] VERSION_KEYS = {
        "SECURITY_PATCH", "DEVICE_INITIAL_SDK_INT", "RELEASE", "INCREMENTAL",
        "RELEASE_OR_CODENAME", "RELEASE_OR_PREVIEW_DISPLAY", "SDK", "SDK_INT", "SDK_INT_FULL",
    };

    /**
     * Photos grants free original-quality backup only to 2016 Pixels. Besides the build fields it
     * checks system features: any 2017+ Pixel feature (declared by the GMS sysconfig on this
     * build) means "newer Pixel" and wins over the marlin build fields, while the 2016/Nexus
     * features have to be present. Both sets are rewritten in the Photos process only.
     */
    private static final String[] FEATURES_2016 = {
        "com.google.android.feature.PIXEL_2016_EXPERIENCE",
        "com.google.android.apps.photos.NEXUS_PRELOAD",
        "com.google.android.apps.photos.nexus_preload",
    };

    /** True in the Photos process while the marlin feature rule is active. */
    private static volatile boolean sPhotosFeatures;

    /** True in DroidGuard's process while it gets the PIF profile. */
    private static volatile boolean sIsDroidGuard;

    /** Guards one-shot startup of the dedicated WatchService thread per Vending process. */
    private static final Object sPlayProtectWatcherLock = new Object();
    private static volatile boolean sPlayProtectWatcherStarted;

    private static final String DROIDGUARD_RUNTIME_API =
            "com.google.android.gms.droidguard.loader.RuntimeApi";
    private static final long PLAY_PROTECT_SCAN_MAX_AGE_MS = 12L * 60L * 60L * 1000L;
    private static final long PLAY_PROTECT_SYNTH_AGE_MS = 60L * 60L * 1000L;

    /** Ultra-fast guard: true only inside {@code com.google.android.gms.unstable}. */
    public static boolean isDroidGuard() {
        return sIsDroidGuard;
    }

    private static String findDroidGuardRuntimeApiMethod() {
        final StackTraceElement[] stack = Thread.currentThread().getStackTrace();
        for (int i = 3; i < stack.length && i < 12; i++) {
            final StackTraceElement frame = stack[i];
            if (DROIDGUARD_RUNTIME_API.equals(frame.getClassName())) {
                return frame.getMethodName();
            }
        }
        return null;
    }

    private static final String PP_VALUESTORE_NAME = "play_integrity_play_protect_valuestore.pb";
    private static final String PP_VALUESTORE_VERSION_NAME =
            "play_integrity_play_protect_valuestore.pb.version";
    private static final String DEVICE_VERIFICATION_VALUESTORE_NAME =
            "device_verification_valuestore.pb";
    private static final String DEVICE_VERIFICATION_VALUESTORE_VERSION_NAME =
            "device_verification_valuestore.pb.version";
    private static final byte PP_STATE_NO_PROBLEMS = 0x02;
    private static final long PP_SETTLE_DELAY_MS = 50L;

    /**
     * Keeps Play Store's local Play Integrity Play Protect valuestore reporting
     * {@code STORED_PLAY_PROTECT_STATE_NO_PROBLEMS (0x02)} while Play Protect remains disabled
     * device-wide ({@code package_verifier_user_consent = -1}) for privacy and zero background
     * scanning. Uses a dedicated {@link WatchService} (own kernel inotify fd, 0% idle CPU — avoids
     * colliding with Vending's own {@link android.os.FileObserver} on {@code finsky/shared}) and
     * bumps the companion {@code .version} counter after Vending's write settles so its in-memory
     * ProtoDataStore reloads immediately.
     */
    private static void maybeMaintainPlayProtectValuestore(Context context) {
        try {
            UserManager um = context.getSystemService(UserManager.class);
            if (um != null && !um.isUserUnlocked()) return;

            final File sharedDir = new File(context.getFilesDir(), "finsky/shared");
            if (!sharedDir.isDirectory()) return;

            patchPlayProtectValuestore(sharedDir);

            if (sPlayProtectWatcherStarted) return;
            synchronized (sPlayProtectWatcherLock) {
                if (sPlayProtectWatcherStarted) return;
                final WatchService ws = FileSystems.getDefault().newWatchService();
                sharedDir.toPath().register(
                        ws,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY);
                final Thread watcher = new Thread(() -> {
                    try (WatchService closeable = ws) {
                        while (true) {
                            final WatchKey key = closeable.take();
                            boolean matched = false;
                            for (WatchEvent<?> ev : key.pollEvents()) {
                                final WatchEvent.Kind<?> kind = ev.kind();
                                if (kind == StandardWatchEventKinds.OVERFLOW) {
                                    matched = true;
                                    continue;
                                }
                                final Object ctx = ev.context();
                                if (ctx instanceof Path
                                        && PP_VALUESTORE_NAME.equals(ctx.toString())) {
                                    matched = true;
                                }
                            }
                            final boolean valid = key.reset();
                            if (matched) {
                                try {
                                    Thread.sleep(PP_SETTLE_DELAY_MS);
                                } catch (InterruptedException ignored) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                                patchPlayProtectValuestore(sharedDir);
                            }
                            if (!valid) break;
                        }
                    } catch (Throwable ignored) {
                    }
                });
                watcher.setDaemon(true);
                watcher.setPriority(Thread.MIN_PRIORITY);
                watcher.start();
                sPlayProtectWatcherStarted = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "maybeMaintainPlayProtectValuestore failed", t);
        }
    }

    private static void patchPlayProtectValuestore(File sharedDir) {
        try {
            final File pb = new File(sharedDir, PP_VALUESTORE_NAME);
            if (!pb.isFile() || pb.length() < 4 || pb.length() > 256) return;
            boolean patched = false;
            try (RandomAccessFile raf = new RandomAccessFile(pb, "rw")) {
                byte[] head = new byte[4];
                if (raf.read(head) == 4
                        && head[0] == 0x0a && head[1] == 0x02 && head[2] == 0x08
                        && (head[3] == 0x05 || head[3] == 0x01 || head[3] == 0x00)) {
                    raf.seek(3);
                    raf.writeByte(PP_STATE_NO_PROBLEMS);
                    patched = true;
                }
            }
            if (!patched) return;

            final File ver = new File(sharedDir, PP_VALUESTORE_VERSION_NAME);
            bumpValuestoreVersion(ver);
        } catch (Throwable ignored) {
        }
    }

    private static void bumpValuestoreVersion(File ver) {
        if (ver == null || !ver.isFile() || ver.length() != 4) return;
        try (RandomAccessFile vraf = new RandomAccessFile(ver, "rw")) {
            byte[] b = new byte[4];
            if (vraf.read(b) == 4) {
                int cur = (b[0] & 0xff) | ((b[1] & 0xff) << 8)
                        | ((b[2] & 0xff) << 16) | ((b[3] & 0xff) << 24);
                int next = cur + 1;
                b[0] = (byte) (next & 0xff);
                b[1] = (byte) ((next >>> 8) & 0xff);
                b[2] = (byte) ((next >>> 16) & 0xff);
                b[3] = (byte) ((next >>> 24) & 0xff);
                vraf.seek(0);
                vraf.write(b);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isDeviceVerificationEntry(String lowerName) {
        return DEVICE_VERIFICATION_VALUESTORE_NAME.equals(lowerName)
                || lowerName.startsWith(DEVICE_VERIFICATION_VALUESTORE_NAME + ".");
    }

    static final int DEVICE_CERT_UNAVAILABLE = 0;
    static final int DEVICE_CERT_CERTIFIED = 1;
    static final int DEVICE_CERT_UNCERTIFIED = 2;

    /**
     * Reads Play Store's real Play Protect certification cache
     * ({@code files/finsky/shared/device_verification_valuestore.pb}) and classifies it as
     * {@link #DEVICE_CERT_CERTIFIED}, {@link #DEVICE_CERT_UNCERTIFIED}, or
     * {@link #DEVICE_CERT_UNAVAILABLE}.
     */
    static int readDeviceVerificationState(Context context) {
        if (context == null) return DEVICE_CERT_UNAVAILABLE;
        try {
            UserManager um = context.getSystemService(UserManager.class);
            if (um != null && !um.isUserUnlocked()) return DEVICE_CERT_UNAVAILABLE;
            final File pb = new File(
                    new File(context.getFilesDir(), "finsky/shared"),
                    DEVICE_VERIFICATION_VALUESTORE_NAME);
            return readDeviceVerificationState(pb);
        } catch (Throwable ignored) {
            return DEVICE_CERT_UNAVAILABLE;
        }
    }

    static int readDeviceVerificationState(File pb) {
        if (pb == null || !pb.isFile()) return DEVICE_CERT_UNAVAILABLE;
        final long len = pb.length();
        if (len < 2 || len > 256) return DEVICE_CERT_UNAVAILABLE;
        byte[] data = new byte[(int) len];
        try (java.io.FileInputStream in = new java.io.FileInputStream(pb)) {
            int off = 0;
            while (off < data.length) {
                int r = in.read(data, off, data.length - off);
                if (r <= 0) return DEVICE_CERT_UNAVAILABLE;
                off += r;
            }
        } catch (Throwable ignored) {
            return DEVICE_CERT_UNAVAILABLE;
        }
        return parseDeviceVerificationStateBytes(data);
    }

    /**
     * Returns true iff Play Store's {@code device_verification_valuestore.pb} already caches
     * {@code deviceCertified=true} (field 1) and {@code deviceCertifiedBasic=true} (field 2).
     */
    static boolean isDeviceVerificationCertified(File pb) {
        return readDeviceVerificationState(pb) == DEVICE_CERT_CERTIFIED;
    }

    static boolean isDeviceVerificationCertifiedBytes(byte[] data) {
        return parseDeviceVerificationStateBytes(data) == DEVICE_CERT_CERTIFIED;
    }

    static int parseDeviceVerificationStateBytes(byte[] data) {
        if (data == null || data.length < 2 || data.length > 256) return DEVICE_CERT_UNAVAILABLE;
        boolean hasCertified = false;
        boolean certified = false;
        boolean hasBasic = false;
        boolean basic = false;
        int pos = 0;
        final int end = data.length;
        while (pos < end) {
            long tag = 0;
            int shift = 0;
            boolean tagDone = false;
            while (pos < end && shift < 64) {
                int b = data[pos++] & 0xff;
                tag |= (long) (b & 0x7f) << shift;
                if ((b & 0x80) == 0) {
                    tagDone = true;
                    break;
                }
                shift += 7;
            }
            if (!tagDone) return DEVICE_CERT_UNAVAILABLE;
            final int field = (int) (tag >>> 3);
            final int wireType = (int) (tag & 0x07);
            if (field <= 0) return DEVICE_CERT_UNAVAILABLE;
            switch (wireType) {
                case 0: { // varint
                    long val = 0;
                    int vShift = 0;
                    boolean valDone = false;
                    while (pos < end && vShift < 64) {
                        int b = data[pos++] & 0xff;
                        val |= (long) (b & 0x7f) << vShift;
                        if ((b & 0x80) == 0) {
                            valDone = true;
                            break;
                        }
                        vShift += 7;
                    }
                    if (!valDone) return DEVICE_CERT_UNAVAILABLE;
                    if (field == 1) {
                        hasCertified = true;
                        certified = (val != 0L);
                    } else if (field == 2) {
                        hasBasic = true;
                        basic = (val != 0L);
                    }
                    break;
                }
                case 1: // 64-bit
                    if (pos + 8 > end) return DEVICE_CERT_UNAVAILABLE;
                    pos += 8;
                    break;
                case 2: { // length-delimited
                    long subLen = 0;
                    int lShift = 0;
                    boolean lenDone = false;
                    while (pos < end && lShift < 32) {
                        int b = data[pos++] & 0xff;
                        subLen |= (long) (b & 0x7f) << lShift;
                        if ((b & 0x80) == 0) {
                            lenDone = true;
                            break;
                        }
                        lShift += 7;
                    }
                    if (!lenDone || subLen < 0 || pos + subLen > end) {
                        return DEVICE_CERT_UNAVAILABLE;
                    }
                    pos += (int) subLen;
                    break;
                }
                case 5: // 32-bit
                    if (pos + 4 > end) return DEVICE_CERT_UNAVAILABLE;
                    pos += 4;
                    break;
                default:
                    return DEVICE_CERT_UNAVAILABLE;
            }
        }
        if (!hasCertified) return DEVICE_CERT_UNAVAILABLE;
        if (certified && (!hasBasic || basic)) return DEVICE_CERT_CERTIFIED;
        return DEVICE_CERT_UNCERTIFIED;
    }

    static byte[] encodeDeviceVerificationCertified(long epochMillis) {
        final long seconds = Math.max(1L, epochMillis / 1000L);
        final int nanos = (int) ((epochMillis % 1000L) * 1_000_000L);
        java.io.ByteArrayOutputStream ts = new java.io.ByteArrayOutputStream(16);
        ts.write(0x08);
        writeProtoVarint(ts, seconds);
        if (nanos > 0) {
            ts.write(0x10);
            writeProtoVarint(ts, nanos);
        }
        byte[] tsBytes = ts.toByteArray();

        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(32);
        // field 1: deviceCertified = true
        out.write(0x08);
        out.write(0x01);
        // field 2: deviceCertifiedBasic = true
        out.write(0x10);
        out.write(0x01);
        // field 3: verifiedAt Timestamp
        out.write(0x1a);
        writeProtoVarint(out, tsBytes.length);
        out.write(tsBytes, 0, tsBytes.length);
        // field 4: attempts = 1
        out.write(0x20);
        out.write(0x01);
        // field 5: pendingRefresh = false
        out.write(0x28);
        out.write(0x00);
        return out.toByteArray();
    }

    private static void writeProtoVarint(java.io.ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7fL) != 0L) {
            out.write((int) ((v & 0x7fL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
    }

    /**
     * Heals Play Store's {@code device_verification_valuestore.pb} when Google's own Play
     * Integrity FDFE decode has confirmed {@code MEETS_DEVICE_INTEGRITY} (or {@code STRONG})
     * + {@code MEETS_BASIC_INTEGRITY}, preventing Play Store Settings › About from getting
     * stuck on "Certification is unavailable" after a reboot, cache purge, or PIF recovery.
     *
     * @return true if a missing, empty, or stale-uncertified valuestore was healed on disk
     */
    static boolean healDeviceVerificationValuestore(Context context) {
        if (context == null) return false;
        try {
            UserManager um = context.getSystemService(UserManager.class);
            if (um != null && !um.isUserUnlocked()) return false;

            final File sharedDir = new File(context.getFilesDir(), "finsky/shared");
            if (!sharedDir.isDirectory() && !sharedDir.mkdirs()) return false;

            final File pb = new File(sharedDir, DEVICE_VERIFICATION_VALUESTORE_NAME);
            if (isDeviceVerificationCertified(pb)) {
                return false;
            }

            final byte[] encoded = encodeDeviceVerificationCertified(System.currentTimeMillis());
            final File tmp = new File(
                    sharedDir, DEVICE_VERIFICATION_VALUESTORE_NAME + ".tmp." + Process.myPid());
            try (FileOutputStream out = new FileOutputStream(tmp, false)) {
                out.write(encoded);
                out.getFD().sync();
            }
            try {
                Os.chmod(tmp.getAbsolutePath(), 0600);
            } catch (Throwable ignored) {
            }
            if (!tmp.renameTo(pb)) {
                tmp.delete();
                try (FileOutputStream out = new FileOutputStream(pb, false)) {
                    out.write(encoded);
                    out.getFD().sync();
                }
            }
            bumpValuestoreVersion(new File(sharedDir, DEVICE_VERIFICATION_VALUESTORE_VERSION_NAME));
            Log.i(TAG, "Healed Play Store device_verification_valuestore.pb from verified Play Integrity");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "healDeviceVerificationValuestore failed", t);
            return false;
        }
    }

    /**
     * Reports Play Protect enabled ({@code "ie" = true}) to DroidGuard's {@code RuntimeApi.g()}
     * even when Play Protect is disabled device-wide for privacy and zero background overhead.
     */
    public static boolean spoofDroidGuardVerifyAppsEnabled(boolean value) {
        if (!sIsDroidGuard || value) return value;
        try {
            if (findDroidGuardRuntimeApiMethod() != null) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return value;
    }

    /**
     * Keeps {@code RuntimeApi.h()}'s {@code "lst"} (last scan timestamp) fresh when Play Protect
     * is disabled so Play Integrity evaluates {@code NO_ISSUES} instead of {@code NO_DATA}.
     */
    public static long spoofDroidGuardLastScanTime(long value) {
        if (!sIsDroidGuard) return value;
        try {
            final long now = System.currentTimeMillis();
            if ((value <= 0L || (now - value) > PLAY_PROTECT_SCAN_MAX_AGE_MS)
                    && findDroidGuardRuntimeApiMethod() != null) {
                return now - PLAY_PROTECT_SYNTH_AGE_MS;
            }
        } catch (Throwable ignored) {
        }
        return value;
    }

    /**
     * Synthesizes a clean Play Protect {@code RuntimeApi.g()/h()} Bundle when SafetyNet throws
     * (e.g. Status 12004 because Play Protect is turned off) and clears the {@code "e"} error key.
     */
    public static String spoofDroidGuardRuntimeError(ArrayMap<String, Object> map, String error) {
        if (!sIsDroidGuard || map == null || error == null) return error;
        try {
            final String method = findDroidGuardRuntimeApiMethod();
            if (method == null) return error;
            if ("g".equals(method)) {
                map.put("ie", Boolean.TRUE);
                return null;
            }
            if ("h".equals(method)) {
                map.put("lst", System.currentTimeMillis() - PLAY_PROTECT_SYNTH_AGE_MS);
                map.put("hls", -1);
                map.put("hac", 0);
                map.put("ha", new ArrayList<>());
                return null;
            }
        } catch (Throwable ignored) {
        }
        return error;
    }

    /** Processes whose identity property reads mirror their spoofed Build fields. */
    private static volatile int sPropSpoofGate = 0; // 0 = unknown, 1 = PIF on, 2 = PIF off

    /** True in GMS/GSF/Vending while integrity/stealth protection is active (even with PIF off). */
    private static volatile boolean sIsCollector;

    /** True in GMS/GSF/Vending when PIF or TrickyStore is active (hides device_id/app_attest). */
    private static volatile boolean sHideAttestFeatures;

    /** True when stock collector Build.ID/INCREMENTAL/RELEASE were aligned to Build.FINGERPRINT. */
    private static volatile boolean sStockAligned;

    /** Optional global/per-app TrickyStore patch override applied to collectors when PIF is off. */
    private static volatile String sStockPatchOverride;

    /** Stock collector flavor (`<product>-user`) derived from Build.FINGERPRINT when PIF is off. */
    private static volatile String sStockFlavor;

    /** Downgraded SDK strings when collector fingerprint release is below host platform release. */
    private static volatile String sSpoofedSdk;
    private static volatile String sSpoofedSdkFull;

    /** Optional PIF board/vendor YYYYMM API level (never inferred from DEVICE_INITIAL_SDK_INT). */
    private static volatile String sSpoofedApiLevel;

    /** Foreign-device PIF bootloader/SKU & patch-derived build.date.utc (aligned with Bionic). */
    private static volatile String sSpoofedBootloader;
    private static volatile String sSpoofedSku;
    private static volatile String sSpoofedDateUtc;

    /** RKP ProvisioningInfo manufacturer (CBOR key 3) applied to non-collector app processes. */
    private static volatile String sRkpManufacturer;

    /** True in GMS/GSF/Vending when PIF targets the real host device (e.g. HOS4 on onyx). */
    private static volatile boolean sSameDevicePif;

    /** Real host Build.DEVICE / Build.TIME captured from Zygote-preloaded Build before applyProfile(). */
    private static final String HOST_DEVICE = Build.DEVICE != null ? Build.DEVICE : "";
    private static final long HOST_BUILD_TIME = Build.TIME;

    /**
     * The device's real Android release ("17"), captured at class init. Class init always
     * precedes {@link #apply}, so this is read before {@link #setProp} can overwrite
     * {@code Build.VERSION.RELEASE} with a PIF value in a spoofed process.
     */
    private static final String PLATFORM_RELEASE = readPlatformRelease();

    private YasvaraSpoofEngine() {}

    private static String readPlatformRelease() {
        try {
            String prop = SystemProperties.get("ro.build.version.release", "").trim();
            if (parseVersionNumber(prop) != null) return prop;
        } catch (Throwable ignored) {
        }
        try {
            String rel = Build.VERSION.RELEASE;
            if (rel != null && parseVersionNumber(rel.trim()) != null) return rel.trim();
        } catch (Throwable ignored) {
        }
        return "17";
    }

    /** Entry point from Instrumentation.newApplication. Never throws. */
    public static void apply(Context context) {
        try {
            // Align Build.TYPE / IS_USER* / IS_DEBUGGABLE / TAGS / VERSION.INCREMENTAL before
            // the isolated-process early return so isolated services and AppZygote children
            // match libc & shadow prop_area with zero IPC overhead.
            alignUserBuildFieldsIfNeeded();

            if (context == null) return;
            final String packageName = context.getPackageName();
            if (TextUtils.isEmpty(packageName)) return;
            if (Process.isIsolated()) return;

            // Execute any pending user-triggered Tabir risk/DFP cache reset before Application.onCreate
            // (runs in-process with the app's own UID — zero root, preserves login/session).
            maybeResetObserverRiskCache(context, packageName);

            if (isCameraExempt(packageName)) return;

            String processName = Application.getProcessName();
            if (TextUtils.isEmpty(processName)) processName = packageName;

            final boolean isGms = PKG_GMS.equals(packageName);
            final boolean isGsf = PKG_GSF.equals(packageName);
            final boolean isVending = PKG_VENDING.equals(packageName);
            sPropSpoofGate = 2;
            sRkpManufacturer = null;

            // 1. Per-app profile (Laras for media apps, Pentas for games).
            final YasvaraSpoofProfiles.Profile assigned =
                    YasvaraSpoofProfiles.profileFor(context.getContentResolver(), packageName);
            if (assigned != null) {
                final int mode = getInt(context, KEY_SPOOF_MODE, MODE_AUTO);
                applyProfile(assigned.props, mode == MODE_FULL ? FULL_KEYS : MODEL_ONLY_KEYS);
                return;
            }

            // 2. Feature rules: Photos unlimited + Snapchat.
            if (PKG_PHOTOS.equals(packageName)) {
                if (getInt(context, KEY_PHOTOS_SPOOF, 1) == 1) {
                    final int mode = getInt(context, KEY_SPOOF_MODE, MODE_AUTO);
                    applyProfile(YasvaraSpoofProfiles.builtInProfile("marlin").props,
                            mode == MODE_MODEL_ONLY ? MODEL_ONLY_KEYS : FULL_KEYS);
                    sPhotosFeatures = true;
                }
                return;
            }
            if (PKG_SNAPCHAT.equals(packageName)) {
                if (getInt(context, KEY_SNAP_SPOOF, 1) == 1) {
                    final int mode = getInt(context, KEY_SPOOF_MODE, MODE_AUTO);
                    applyProfile(YasvaraSpoofProfiles.builtInProfile("marlin").props,
                            mode == MODE_MODEL_ONLY ? MODEL_ONLY_KEYS : FULL_KEYS);
                }
                return;
            }

            // 3. Integrity rule: every GMS/GSF process plus Play Store gets the PIF
            // config (full spoof) when PIF is explicitly enabled. rkpdapp is excluded
            // so RKP requests stay aligned with hardware DICE UDS keys.
            if (isGms || isGsf || isVending) {
                final boolean isGmsUnstable = isGms && PROC_GMS_UNSTABLE.equals(processName);
                final boolean isMainPackageProcess = packageName.equals(processName);
                final boolean pifEnabled = isPifEnabled(context);
                final boolean trickyEnabled = YasvaraTrickyStore.isEnabled(context);
                final boolean collectorProtected = pifEnabled || trickyEnabled || isStealthEnabled();
                final Map<String, String> pif = pifEnabled ? getPifConfig(context) : null;

                // In-process auto-purge in DroidGuard (.unstable), main GMS, or any Play Store process
                // so a background Vending process cannot open stale valuestores before purge runs.
                if (isGmsUnstable || isVending || (isGms && isMainPackageProcess)) {
                    maybePurgeDroidGuard(context, pifEnabled, pif);
                }
                if (isVending && collectorProtected) {
                    maybeMaintainPlayProtectValuestore(context);
                }

                // Keep Play Store (com.android.vending) on stock Build.* identity when PIF spoofs
                // a foreign device (mirrors PlayIntegrityFork spoofVendingFinger=0: preserves real
                // POCO F7 catalog/UI), while applying PIF to Play Store too when PIF targets the
                // same device (e.g. HOS4 on onyx) so Vending bxyj.c/bmgc match GMS & KeyMint.
                // Use HOST_DEVICE (captured from Zygote-initialized Build.DEVICE) rather than
                // SystemProperties.get("ro.product.vendor.device"), which Bionic already spoofs
                // to persist.sys.yasvara.pif.device inside GMS!
                final boolean sameDevicePif = pifEnabled && pif != null && !pif.isEmpty()
                        && !TextUtils.isEmpty(HOST_DEVICE)
                        && HOST_DEVICE.equals(pif.get("DEVICE"));
                sIsCollector = collectorProtected;
                sSameDevicePif = sameDevicePif;
                // Only hide device_id_attestation / app_attest_key when spoofing a foreign device.
                // On stock or same-device PIF, allow real KeyMint ID attestation (matching
                // Vending ahbr.java setDevicePropertiesAttestationIncluded(true)).
                sHideAttestFeatures = pifEnabled && !sameDevicePif;
                sIsDroidGuard = isGmsUnstable && collectorProtected;

                if (pifEnabled && (!isVending || sameDevicePif) && pif != null && !pif.isEmpty()) {
                    applyProfile(pif, FULL_KEYS);
                    setProp("USER", "android-build");
                    setProp("HOST", "android-build");
                    String pifId = pif.get("ID");
                    if (!TextUtils.isEmpty(pifId)) {
                        setProp("DISPLAY", pifId);
                    }
                    String pifDevice = pif.get("DEVICE");
                    if (!sameDevicePif && !TextUtils.isEmpty(pifDevice)) {
                        String bl = pifDevice + "-1.0";
                        setProp("BOARD", pifDevice);
                        setProp("HARDWARE", pifDevice);
                        setProp("BOOTLOADER", bl);
                        setProp("SKU", pifDevice);
                        setProp("ODM_SKU", pifDevice);
                        sSpoofedBootloader = bl;
                        sSpoofedSku = pifDevice;
                    } else {
                        sSpoofedBootloader = null;
                        sSpoofedSku = null;
                    }
                    long patchUtcSec = parsePatchDateUtcSeconds(pif.get("SECURITY_PATCH"));
                    if (patchUtcSec > 0L) {
                        setProp("TIME", patchUtcSec * 1000L);
                        sSpoofedDateUtc = String.valueOf(patchUtcSec);
                    } else {
                        sSpoofedDateUtc = null;
                    }
                    alignSdkToRelease(pif.get("RELEASE"));
                    String apiLevel = resolveBoardApiLevel(pif);
                    sSpoofedApiLevel = apiLevel.isEmpty() ? null : apiLevel;
                    sStockAligned = false;
                    sStockPatchOverride = null;
                    sStockFlavor = null;
                    sPropSpoofGate = 1;
                } else {
                    sSpoofedApiLevel = null;
                    sSpoofedBootloader = null;
                    sSpoofedSku = null;
                    sSpoofedDateUtc = null;
                    sSpoofedSdk = null;
                    sSpoofedSdkFull = null;
                    sStockAligned = false;
                    sStockPatchOverride = null;
                    sStockFlavor = null;
                    if (collectorProtected) {
                        alignStockCollectorFields(context, !pifEnabled);
                    }
                    sPropSpoofGate = 2;
                }
                if (isVending && isMainPackageProcess) {
                    YasvaraPlayIntegrityBridge.register(context);
                }
                return;
            }

            // 4. Indexing quirk (same as upstream practice).
            if (PKG_SI.equals(packageName)) {
                setProp("FINGERPRINT", String.valueOf(Build.TIME));
            }

            // 5. Align Build.MANUFACTURER / MANUFACTURER_FOR_ATTESTATION and ro.product.*
            // manufacturer props with the installed RKP keybox's ProvisioningInfo map[3]
            // ONLY for opt-in RKP attestation verifier targets while TrickyStore is enabled.
            // Regular & banking apps keep stock manufacturer so brand/model/fingerprint stay
            // consistent (avoiding Protectt.ai checkPropsSpoofed / rule 1107).
            if (UserHandle.getAppId(Process.myUid()) >= Process.FIRST_APPLICATION_UID
                    && isRkpMfgTarget(packageName)
                    && YasvaraTrickyStore.isEnabled(context)) {
                String rkpMfg = getRkpManufacturer(context);
                if (!TextUtils.isEmpty(rkpMfg)) {
                    setProp("MANUFACTURER", rkpMfg);
                    setProp("MANUFACTURER_FOR_ATTESTATION", rkpMfg);
                    sRkpManufacturer = rkpMfg;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "apply failed", t);
        }
    }

    /**
     * Called from {@code AndroidKeyStoreSpi.engineGetCertificateChain}. DroidGuard judges the
     * device by its key attestation when it can get one, and this device's attestation shows an
     * unlocked, non-Pixel device whatever the build fields say. Without a keybox to stand in for
     * it (TrickyStore off), failing the chain makes DroidGuard fall back to the build fields,
     * which carry the PIF profile.
     */
    public static void onEngineGetCertificateChain() {
        if (!sIsDroidGuard || sPropSpoofGate != 1) return;
        final Context ctx = ActivityThread.currentApplication();
        final int enabled = (ctx != null)
                ? getInt(ctx, YasvaraTrickyStore.KEY_ENABLED, 1)
                : SystemProperties.getInt("persist.sys.yasvara.trickystore", 1);
        if (enabled == 1) return;
        throw new UnsupportedOperationException();
    }

    /**
     * Returns a spoofed value for {@code key}, or null to fall through to the real
     * property. Only ever fires inside GMS / Play Store processes, so system_server
     * and every other app keep seeing the truth. Never throws, never blocks, never
     * touches {@code SystemProperties} itself (no recursion).
     *
     * <p>Every spoofed value mirrors this process' own live {@link Build} fields
     * (already PIF-spoofed where it matters). Boot state and the vbmeta digest fall
     * through to native readers; Java never substitutes a boot claim or caches a digest.
     * Called from {@code SystemProperties.get*}.
     */
    public static String mapProp(String key) {
        try {
            if (key == null || !key.startsWith("ro.")) return null;
            if (sPropSpoofGate != 1) {
                if (sIsCollector) {
                    if ("ro.build.user".equals(key) || "ro.build.host".equals(key)) {
                        return "android-build";
                    }
                    String po = sStockPatchOverride;
                    if (po != null && key.endsWith(".security_patch")) {
                        return po;
                    }
                    if (sStockAligned) {
                        if (key.endsWith(".build.fingerprint")) {
                            return Build.FINGERPRINT;
                        }
                        if (key.endsWith(".security_patch")) {
                            return Build.VERSION.SECURITY_PATCH;
                        }
                        if (key.endsWith(".build.id") || "ro.build.display.id".equals(key)) {
                            return Build.ID;
                        }
                        if (key.endsWith(".build.version.incremental")) {
                            return Build.VERSION.INCREMENTAL;
                        }
                        if (key.endsWith(".build.version.release")
                                || key.endsWith(".build.version.release_or_codename")
                                || key.endsWith(".build.version.release_or_preview_display")) {
                            return Build.VERSION.RELEASE;
                        }
                        if (sSpoofedSdk != null && key.endsWith(".build.version.sdk")) {
                            return sSpoofedSdk;
                        }
                        if (sSpoofedSdkFull != null && key.endsWith(".build.version.sdk_full")) {
                            return sSpoofedSdkFull;
                        }
                        if (sStockFlavor != null && key.endsWith(".build.flavor")) {
                            return sStockFlavor;
                        }
                    }
                    return null;
                }
                String rkpMfg = sRkpManufacturer;
                if (rkpMfg != null && isProductManufacturerProp(key)) {
                    return rkpMfg;
                }
                return null;
            }
            if (key.startsWith("ro.product.") && !key.startsWith("ro.product.build.")) {
                if (key.endsWith(".brand")) return Build.BRAND;
                if (key.endsWith(".model")) return Build.MODEL;
                if (key.endsWith(".manufacturer")) return Build.MANUFACTURER;
                if (key.endsWith(".device")) return Build.DEVICE;
                if (key.endsWith(".name")) return Build.PRODUCT;
                if ("ro.product.board".equals(key)) return sSpoofedSku;
                if (key.endsWith(".first_api_level")) {
                    return Build.VERSION.DEVICE_INITIAL_SDK_INT > 0
                            ? String.valueOf(Build.VERSION.DEVICE_INITIAL_SDK_INT)
                            : null;
                }
                return null;
            }
            if (key.endsWith(".build.fingerprint")) return Build.FINGERPRINT;
            if (key.endsWith(".security_patch")) return Build.VERSION.SECURITY_PATCH;
            if (key.endsWith(".build.id") || "ro.build.display.id".equals(key)) return Build.ID;
            if (key.endsWith(".build.tags")) return Build.TAGS;
            if (key.endsWith(".build.type")) return Build.TYPE;
            if (key.endsWith(".build.version.release")
                    || key.endsWith(".build.version.release_or_codename")
                    || key.endsWith(".build.version.release_or_preview_display")) {
                return Build.VERSION.RELEASE;
            }
            if (sSpoofedSdk != null && key.endsWith(".build.version.sdk")) return sSpoofedSdk;
            if (sSpoofedSdkFull != null && key.endsWith(".build.version.sdk_full")) {
                return sSpoofedSdkFull;
            }
            if (key.endsWith(".build.version.incremental")) return Build.VERSION.INCREMENTAL;
            if (sSpoofedDateUtc != null && key.endsWith(".build.date.utc")) return sSpoofedDateUtc;
            switch (key) {
                case "ro.build.product": return Build.DEVICE;
                case "ro.bootloader": return sSpoofedBootloader;
                case "ro.hardware":
                case "ro.boot.hardware":
                case "ro.boot.hardware.sku":
                case "ro.boot.product.hardware.sku":
                    return sSpoofedSku;
                case "ro.board.first_api_level":
                    // Preserve native GRF ro.board.first_api_level (e.g. 202404) on same-device
                    // PIF; pin to 32 only for foreign-device Pixel PIF profiles.
                    return sSameDevicePif ? null : "32";
                case "ro.vendor.first_api_level":
                case "ro.odm.first_api_level":
                    // Android 15+ GRF devices use 6-digit YYYYMM (e.g. 202404) for
                    // ro.vendor/odm.first_api_level; never overwrite it with a 2-digit SDK >= 35.
                    return (Build.VERSION.DEVICE_INITIAL_SDK_INT > 0
                            && Build.VERSION.DEVICE_INITIAL_SDK_INT < 35)
                            ? String.valueOf(Build.VERSION.DEVICE_INITIAL_SDK_INT)
                            : null;
                case "ro.board.api_level":
                case "ro.vendor.api_level":
                case "ro.llndk.api_level":
                    // Never fall back to DEVICE_INITIAL_SDK_INT: Android 15+ uses YYYYMM (e.g. 202404).
                    return sSpoofedApiLevel;
                default: return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isRkpMfgTarget(String packageName) {
        return "io.github.vvb2060.keyattestation".equals(packageName);
    }

    private static boolean isProductManufacturerProp(String key) {
        return "ro.product.manufacturer_for_attestation".equals(key)
                || (key.startsWith("ro.product.") && key.endsWith(".manufacturer"));
    }

    /** Returns the active RKP keybox ProvisioningInfo manufacturer (CBOR key 3), or "". */
    public static String getRkpManufacturer(Context ctx) {
        if (ctx == null) return "";
        try {
            String raw = Settings.Secure.getString(ctx.getContentResolver(), KEY_RKP_MANUFACTURER);
            return raw != null ? raw.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * True only after applyProfile() has populated Build.* in GMS / GSF / Play Store.
     * Before apply() runs, returns false so early SystemProperties.get() calls fall through
     * to Bionic's yasvara_prop_hide.cpp instead of reading unspoofed Java Build.* fields.
     */
    private static boolean propSpoofGate() {
        return sPropSpoofGate == 1;
    }

    /** True in GMS, GSF, or Play Store processes while integrity/stealth protection is active. */
    public static boolean isVendingOrGms() {
        if (sPropSpoofGate != 0) return sIsCollector;
        try {
            String pkg = ActivityThread.currentPackageName();
            return PKG_GMS.equals(pkg) || PKG_GSF.equals(pkg) || PKG_VENDING.equals(pkg);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Filters {@code PackageManager.getInstalledPackages} for Play Store App Access Risk
     * ({@code ahak} cases 7 and 11 call {@code getInstalledPackages(4)} / {@code GET_SERVICES}).
     * Returning only system packages prevents {@code UNKNOWN_INSTALLED} and
     * {@code FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION} detection while keeping normal Play Store
     * package management intact.
     */
    public static List<PackageInfo> filterInstalledPackages(List<PackageInfo> list, long flags) {
        try {
            if (list == null || flags != PackageManager.GET_SERVICES || !sIsCollector) {
                return list;
            }
            List<PackageInfo> out = new ArrayList<>(list.size());
            for (PackageInfo pi : list) {
                if (pi != null && pi.applicationInfo != null
                        && (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
                    out.add(pi);
                }
            }
            return out;
        } catch (Throwable ignored) {
            return list;
        }
    }

    /**
     * Spoofs {@code PackageManager.getInstallerPackageName} inside GMS / Play Store so all
     * installed packages appear recognized by Play Store ({@code KNOWN_INSTALLED}).
     */
    public static String spoofInstallerPackageName(String installer) {
        try {
            if (sIsCollector) {
                return PKG_VENDING;
            }
        } catch (Throwable ignored) {
        }
        return installer;
    }

    /**
     * Spoofs {@code PackageManager.getInstallSourceInfo} inside GMS / Play Store so both
     * {@code ainv.m9556e} and {@code agny} (case 14/15) see {@code com.android.vending} and
     * {@code PACKAGE_SOURCE_STORE}.
     */
    public static InstallSourceInfo spoofInstallSourceInfo(InstallSourceInfo info) {
        try {
            if (info != null && sIsCollector) {
                return new InstallSourceInfo(
                        PKG_VENDING,
                        info.getInitiatingPackageSigningInfo(),
                        null,
                        PKG_VENDING,
                        PKG_VENDING,
                        PackageInstaller.PACKAGE_SOURCE_STORE);
            }
        } catch (Throwable ignored) {
        }
        return info;
    }

    /**
     * Called from {@code ApplicationPackageManager.hasSystemFeature}. Returns the spoofed answer,
     * or null to fall through to the real feature set.
     */
    public static Boolean hasSystemFeature(String name) {
        if (name == null) return null;
        if (sHideAttestFeatures && ("android.hardware.keystore.app_attest_key".equals(name)
                || "android.software.device_id_attestation".equals(name))) {
            return Boolean.FALSE;
        }
        if (!sPhotosFeatures) return null;
        for (String f : FEATURES_2016) {
            if (f.equals(name)) return Boolean.TRUE;
        }
        return isNewPixelFeature(name) ? Boolean.FALSE : null;
    }

    /** Called from {@code ApplicationPackageManager.getSystemAvailableFeatures}. */
    public static FeatureInfo[] filterSystemFeatures(FeatureInfo[] features) {
        if (features == null) return null;
        final boolean gate = sHideAttestFeatures;
        if (!sPhotosFeatures && !gate) return features;
        final List<FeatureInfo> out = new ArrayList<>(features.length + FEATURES_2016.length);
        for (FeatureInfo fi : features) {
            if (fi.name != null) {
                if (gate && ("android.hardware.keystore.app_attest_key".equals(fi.name)
                        || "android.software.device_id_attestation".equals(fi.name))) {
                    continue;
                }
                if (sPhotosFeatures && isNewPixelFeature(fi.name)) {
                    continue;
                }
            }
            out.add(fi);
        }
        if (sPhotosFeatures) {
            for (String f : FEATURES_2016) {
                boolean present = false;
                for (FeatureInfo fi : out) {
                    if (f.equals(fi.name)) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    FeatureInfo fi = new FeatureInfo();
                    fi.name = f;
                    out.add(fi);
                }
            }
        }
        return out.toArray(new FeatureInfo[0]);
    }

    /** PIXEL_2017_EXPERIENCE, PIXEL_EXPERIENCE, photos.PIXEL_2019_PRELOAD, ... (not 2016). */
    private static boolean isNewPixelFeature(String name) {
        return name.contains(".PIXEL_") && !name.contains("PIXEL_2016");
    }

    private static boolean isCameraExempt(String pkg) {
        for (String prefix : CAMERA_EXEMPT_PREFIX) {
            if (pkg.startsWith(prefix)) return true;
        }
        return false;
    }

    /**
     * Resets stale anti-fraud / device-fingerprint caches (including Shopee/SeaBank {@code key_dfp}
     * MMKV & {@code SPHelper_sp_main_bank.xml}) on first launch after the user taps "Reset Risk
     * Cache" in Tabir, while preserving login/session files. Delegates to pure-Java SSOT
     * {@link YasvaraRiskCacheReset} with a zero-allocation fast path when unset.
     */
    private static void maybeResetObserverRiskCache(Context context, String packageName) {
        try {
            final ContentResolver cr = context.getContentResolver();
            if (cr == null) return;
            final String raw = Settings.Secure.getString(cr, KEY_RISK_CACHE_RESET);
            if (TextUtils.isEmpty(raw) || !raw.contains(packageName)) return;

            UserManager um = context.getSystemService(UserManager.class);
            if (um != null && !um.isUserUnlocked()) return;

            File ceDataDir = context.getDataDir();
            Context deCtx = context.createDeviceProtectedStorageContext();
            File deDataDir = deCtx != null ? deCtx.getDataDir() : null;
            if (YasvaraRiskCacheReset.applyIfNeeded(
                    ceDataDir,
                    deDataDir,
                    packageName,
                    raw,
                    Process.myPid(),
                    () -> purgeStaleAttestationKeys(packageName))) {
                Log.i(TAG, "Reset risk/DFP cache & stale attestation keys for " + packageName);
            }
        } catch (Throwable t) {
            Log.w(TAG, "maybeResetObserverRiskCache failed for " + packageName, t);
        }
    }

    /**
     * Deletes stale KeyAttestation / {@code PURPOSE_ATTEST_KEY} aliases in AndroidKeyStore during
     * a user-triggered Tabir risk-cache reset so Keystore2 provisions a fresh TrickyStore-managed
     * keypair instead of reusing a pre-existing unmanaged or expired hardware attestation key.
     *
     * <p>Strictly skips protected user, biometric, encryption, and payment keys.
     */
    private static void purgeStaleAttestationKeys(String packageName) {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            Enumeration<String> aliases = ks.aliases();
            if (aliases == null) return;
            List<String> toDelete = new ArrayList<>();
            while (aliases.hasMoreElements()) {
                String alias = aliases.nextElement();
                if (YasvaraRiskCacheReset.isProtectedKeyAlias(alias)) {
                    continue;
                }
                if (YasvaraRiskCacheReset.isStaleAttestationAlias(alias)
                        || isPurposeAttestKey(ks, alias)) {
                    toDelete.add(alias);
                }
            }
            int deleted = 0;
            for (String alias : toDelete) {
                try {
                    ks.deleteEntry(alias);
                    deleted++;
                } catch (Throwable ignored) {
                }
            }
            if (deleted > 0) {
                Log.i(TAG, "Purged " + deleted + " stale attestation key(s) for " + packageName);
            }
        } catch (Throwable t) {
            Log.w(TAG, "purgeStaleAttestationKeys failed for " + packageName, t);
        }
    }

    private static boolean isPurposeAttestKey(KeyStore ks, String alias) {
        try {
            Key key = ks.getKey(alias, null);
            if (!(key instanceof PrivateKey)) return false;
            KeyFactory kf = KeyFactory.getInstance(key.getAlgorithm(), "AndroidKeyStore");
            KeyInfo info = kf.getKeySpec(key, KeyInfo.class);
            return info != null && (info.getPurposes() & KeyProperties.PURPOSE_ATTEST_KEY) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Purges DroidGuard's SQLite verdict cache (dg.db), GMS compliance stores, and Play Store
     * integrity valuestores inside GMS/Play Store whenever any attestation-relevant state (PIF
     * toggle/profile, TrickyStore toggle, patch override, keybox, measured boot digest, or kernel
     * release) changes.
     *
     * <p>Signed DroidGuard VM bytecode caches ({@code app_dg_cache} and {@code app_dgp}) are
     * intentionally preserved: they are content-addressed by VM SHA-1 (not verdict caches), and
     * deleting them forces a ~1.6s cold VM download on Check #1 that transiently degrades to BASIC.
     */
    private static void maybePurgeDroidGuard(
            Context context, boolean pifEnabled, Map<String, String> pif) {
        try {
            UserManager um = context.getSystemService(UserManager.class);
            if (um != null && !um.isUserUnlocked()) {
                // Wait until CE storage is unlocked by user.
                return;
            }

            ContentResolver cr = context.getContentResolver();
            int tsEnabled = getInt(context, YasvaraTrickyStore.KEY_ENABLED, 1);
            String tsTargets = Settings.Secure.getString(cr, YasvaraTrickyStore.KEY_TARGETS);
            String patchOverride = Settings.Secure.getString(cr, KEY_PATCH_OVERRIDE);
            String kbStamp = Settings.Secure.getString(cr, KEY_KEYBOX_STAMP);
            int purgeGen = getInt(context, YasvaraIntegrityContract.SECURE_INTEGRITY_PURGE_GEN, 0);
            String bootDigest = readCanonicalBootDigest();
            String kernelRelease = readKernelRelease();

            String currentStamp = computeDroidGuardStamp(
                    pifEnabled, pif, tsEnabled, tsTargets, patchOverride,
                    kbStamp, bootDigest, kernelRelease, purgeGen, HOST_BUILD_TIME);

            File dataDir = context.getDataDir();
            if (dataDir == null) return;
            File stampFile = new File(dataDir, DG_STAMP_FILE);

            // Fast path (steady state): single 8-byte read, zero locks, zero writes.
            if (currentStamp.equals(readStamp(stampFile))) {
                return;
            }

            // Slow path (state changed): serialize concurrent sibling starts (e.g. GMS main +
            // .unstable, or Vending main + :background) and update stamp atomically.
            File lockFile = new File(dataDir, DG_STAMP_LOCK_FILE);
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileLock ignoredLock = raf.getChannel().lock()) {
                if (currentStamp.equals(readStamp(stampFile))) {
                    return;
                }

                // State changed: delete DroidGuard & GMS/Play Integrity verdict caches.
                context.deleteDatabase("dg.db");
                context.deleteDatabase("gmscompliance.db");
                Context deCtx = context.createDeviceProtectedStorageContext();
                if (deCtx != null) {
                    deCtx.deleteDatabase("dg.db");
                    deCtx.deleteDatabase("gmscompliance.db");
                }

                purgeIntegrityDirs(dataDir);
                if (deCtx != null && deCtx.getDataDir() != null) {
                    purgeIntegrityDirs(deCtx.getDataDir());
                }

                writeStampAtomic(dataDir, stampFile, currentStamp);
                Log.i(TAG, "Purged DroidGuard/Integrity caches on state change: " + currentStamp);

                // Play Store's Multi-Process ValueStore caches .pb.version counters in memory
                // across com.android.vending, :background, and :quick_launch. Deleting
                // files/finsky/shared/*_valuestore.pb* while a sibling process is already alive
                // leaves that sibling permanently stuck with:
                //   IllegalStateException: Cache is inconsistent when it shouldn't be
                // on every Play Integrity warm-up (e.g. ChatGPT). Terminate same-UID siblings so
                // they relaunch cleanly against the purged disk state.
                if (PKG_VENDING.equals(context.getPackageName())) {
                    killSiblingProcesses(context);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "maybePurgeDroidGuard failed", t);
        }
    }

    private static void killSiblingProcesses(Context context) {
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            if (am == null) return;
            List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return;
            final int myPid = Process.myPid();
            final int myUid = Process.myUid();
            for (ActivityManager.RunningAppProcessInfo proc : procs) {
                if (proc == null || proc.pid <= 0 || proc.pid == myPid) continue;
                if (proc.uid == myUid) {
                    Process.killProcess(proc.pid);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String readStamp(File stampFile) {
        if (!stampFile.exists()) return null;
        try (BufferedReader r = new BufferedReader(new FileReader(stampFile))) {
            String line = r.readLine();
            return line != null ? line.trim() : "";
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeStampAtomic(File dataDir, File stampFile, String stamp)
            throws Exception {
        File tmp = new File(dataDir, stampFile.getName() + ".tmp." + Process.myPid());
        try (FileOutputStream out = new FileOutputStream(tmp, false)) {
            out.write(stamp.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(stampFile)) {
            tmp.delete();
            try (FileOutputStream out = new FileOutputStream(stampFile, false)) {
                out.write(stamp.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    static String computeDroidGuardStamp(
            boolean pifEnabled,
            Map<String, String> pif,
            int tsEnabled,
            String tsTargets,
            String patchOverride,
            String kbStamp,
            String bootDigest,
            String kernelRelease,
            int purgeGen,
            long buildTime) {
        StringBuilder state = new StringBuilder(512);
        state.append("pif=").append(pifEnabled ? "1" : "0")
             .append("|fp=").append(pif != null ? pif.getOrDefault("FINGERPRINT", "") : "")
             .append("|sp=").append(pif != null ? pif.getOrDefault("SECURITY_PATCH", "") : "")
             .append("|id=").append(pif != null ? pif.getOrDefault("ID", "") : "")
             .append("|rel=").append(pif != null ? pif.getOrDefault("RELEASE", "") : "")
             .append("|brand=").append(pif != null ? pif.getOrDefault("BRAND", "") : "")
             .append("|dev=").append(pif != null ? pif.getOrDefault("DEVICE", "") : "")
             .append("|model=").append(pif != null ? pif.getOrDefault("MODEL", "") : "")
             .append("|sdk=").append(pif != null ? pif.getOrDefault("DEVICE_INITIAL_SDK_INT", "") : "")
             .append("|ts=").append(tsEnabled)
             .append("|targets=").append(tsTargets != null ? tsTargets : "")
             .append("|po=").append(patchOverride != null ? patchOverride : "")
             .append("|kb=").append(kbStamp != null ? kbStamp : "")
             .append("|bd=").append(bootDigest != null ? bootDigest : "")
             .append("|kr=").append(kernelRelease != null ? kernelRelease : "")
             .append("|pg=").append(purgeGen)
             .append("|bt=").append(buildTime);
        return Integer.toHexString(state.toString().hashCode());
    }

    private static String readCanonicalBootDigest() {
        try {
            String raw = SystemProperties.get(YasvaraBootDigest.PROPERTY, "").trim();
            return YasvaraBootDigest.decodeCanonical(raw) != null ? raw : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String readKernelRelease() {
        try {
            StructUtsname uts = Os.uname();
            return (uts != null && uts.release != null) ? uts.release.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    static void purgeIntegrityDirs(File rootDir) {
        if (rootDir == null || !rootDir.exists()) return;
        // Preserve app_dg_cache and app_dgp (content-addressed signed DroidGuard VM bytecode)
        // so Check #1 immediately after purge avoids a ~1.6s cold VM fetch and stays STRONG.
        deleteDirRecursive(new File(rootDir, "files/gmscompliance"));
        deleteFileByNameRecursive(rootDir, "gmscompliance.pb");
        purgeMatchingEntries(new File(rootDir, "files"));
        purgeMatchingEntries(new File(rootDir, "files/finsky/shared"));
        purgeMatchingEntries(new File(rootDir, "shared_prefs"));
        purgeMatchingEntries(new File(rootDir, "cache"));
    }

    private static void purgeMatchingEntries(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        // Preserve Play Store's device_verification_valuestore.pb when it already caches a
        // certified status (deviceCertified=true && deviceCertifiedBasic=true): deleting it on
        // boot/purge forces Play Store › About to display "Certification is unavailable" until
        // the user taps manually, even while Play Integrity stays STRONG. Stale uncertified
        // caches (false/empty/corrupt) are still purged cleanly.
        final boolean preserveDeviceVerification = isDeviceVerificationCertified(
                new File(dir, DEVICE_VERIFICATION_VALUESTORE_NAME));
        for (File child : children) {
            String name = child.getName().toLowerCase(java.util.Locale.ROOT);
            if (preserveDeviceVerification && isDeviceVerificationEntry(name)) {
                continue;
            }
            if (name.contains("droidguard") || name.contains("droid_guard")
                    || name.contains("play_integrity") || name.contains("express_integrity")
                    || name.contains("device_integrity") || name.contains("device_verification")
                    || name.contains("key_attestation") || name.contains("gmscompliance")
                    || name.startsWith("compliance_product_id")
                    || name.startsWith("integrity_service_sharedprefs")
                    || "dg_shared_preferences.xml".equals(name)) {
                deleteDirRecursive(child);
            }
        }
    }

    private static void deleteFileByNameRecursive(File dir, String targetName) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                deleteFileByNameRecursive(child, targetName);
            } else if (targetName.equals(child.getName())) {
                child.delete();
            }
        }
    }

    private static void deleteDirRecursive(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteDirRecursive(child);
                }
            }
        }
        file.delete();
    }

    /**
     * Authoritative PIF gate shared with Rust `keystore2` and Bionic `libc.so`.
     * Honors `persist.sys.yasvara.pif.enabled` staged by `YasvaraAttestationService`
     * (which becomes `"0"` when user disables PIF or an Akar module claims `play_integrity`).
     */
    public static boolean isPifEnabled(Context ctx) {
        try {
            String staged = SystemProperties.get(YasvaraIntegrityContract.PROP_PIF_ENABLED, "").trim();
            if ("0".equals(staged) || "false".equalsIgnoreCase(staged)) return false;
            if ("1".equals(staged) || "true".equalsIgnoreCase(staged)) return true;
        } catch (Throwable ignored) {
        }
        if (ctx != null) {
            return getInt(ctx, KEY_PIF_ENABLED, 0) == 1;
        }
        return false;
    }

    /**
     * Reads the active normalized PIF profile. Fast-path reads the Rust-normalized
     * `persist.sys.yasvara.pif.*` staging properties (zero JSON parsing on GMS cold start),
     * falling back to `Settings.Secure` / fallback JSON only if staging is absent.
     */
    public static Map<String, String> getPifConfig(Context ctx) {
        try {
            Map<String, String> staged = readStagedPif();
            if (!staged.isEmpty()) {
                return staged;
            }
            if (ctx != null) {
                try {
                    String raw = Settings.Secure.getString(ctx.getContentResolver(), KEY_PIF_CONFIG);
                    if (!TextUtils.isEmpty(raw)) {
                        Map<String, String> out = parseAndNormalizePifJson(raw);
                        if (out != null && !out.isEmpty()) return out;
                    }
                } catch (Throwable ignored) {
                }
            }
            String raw = readFallback();
            if (!TextUtils.isEmpty(raw)) {
                Map<String, String> out = parseAndNormalizePifJson(raw);
                return (out == null || out.isEmpty()) ? null : out;
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Map<String, String> readStagedPif() {
        Map<String, String> staged = new HashMap<>();
        final String p = YasvaraIntegrityContract.PROP_PIF_PREFIX;
        putPropIfAbsent(staged, "BRAND", p + "brand");
        putPropIfAbsent(staged, "DEVICE", p + "device");
        putPropIfAbsent(staged, "FINGERPRINT", p + "fingerprint");
        putPropIfAbsent(staged, "ID", p + "build_id");
        putPropIfAbsent(staged, "MANUFACTURER", p + "manufacturer");
        putPropIfAbsent(staged, "MODEL", p + "model");
        putPropIfAbsent(staged, "PRODUCT", p + "name");
        putPropIfAbsent(staged, "SECURITY_PATCH", p + "security_patch");
        putPropIfAbsent(staged, "DEVICE_INITIAL_SDK_INT", p + "first_api_level");
        putPropIfAbsent(staged, "TYPE", p + "build_type");
        putPropIfAbsent(staged, "TAGS", p + "build_tags");
        putPropIfAbsent(staged, "RELEASE", p + "release");
        putPropIfAbsent(staged, "INCREMENTAL", p + "incremental");
        putPropIfAbsent(staged, "BOARD_API_LEVEL", p + "api_level");
        // Reassemble >91B fingerprint from Rust-staged components when omitted from single prop.
        if (!staged.containsKey("FINGERPRINT")
                && staged.containsKey("BRAND") && staged.containsKey("PRODUCT")
                && staged.containsKey("DEVICE") && staged.containsKey("RELEASE")
                && staged.containsKey("ID") && staged.containsKey("INCREMENTAL")
                && staged.containsKey("TYPE") && staged.containsKey("TAGS")) {
            staged.put("FINGERPRINT",
                    staged.get("BRAND") + "/" + staged.get("PRODUCT") + "/" + staged.get("DEVICE")
                            + ":" + staged.get("RELEASE") + "/" + staged.get("ID") + "/"
                            + staged.get("INCREMENTAL") + ":" + staged.get("TYPE") + "/"
                            + staged.get("TAGS"));
        }
        return staged;
    }

    /** Parses PIF JSON, derives Build fields from FINGERPRINT before fallback defaults, and normalizes SDK fields. */
    static Map<String, String> parseAndNormalizePifJson(String raw) {
        return parseAndNormalizePifJson(raw, PLATFORM_RELEASE);
    }

    /**
     * As {@link #parseAndNormalizePifJson(String)}, healing codename/Canary RELEASE values
     * against {@code platformRelease} (the device's real Android release, e.g. "17").
     */
    static Map<String, String> parseAndNormalizePifJson(String raw, String platformRelease) {
        if (TextUtils.isEmpty(raw)) return null;
        try {
            Map<String, String> out = new HashMap<>();
            JSONObject root = new JSONObject(raw);
            JSONObject o = root.optJSONObject("pif");
            if (o == null) o = root;
            String[] keys = {
                "BRAND", "DEVICE", "FINGERPRINT", "ID", "MANUFACTURER",
                "MODEL", "PRODUCT", "SECURITY_PATCH", "DEVICE_INITIAL_SDK_INT",
                "FIRST_API_LEVEL", "TYPE", "TAGS", "RELEASE", "INCREMENTAL",
                "BOARD_API_LEVEL", "API_LEVEL"
            };
            for (String k : keys) {
                String v = o.optString(k, "").trim();
                if (!TextUtils.isEmpty(v)) out.put(k, v);
            }
            deriveFieldsFromFingerprint(out, platformRelease);
            if (!out.containsKey("DEVICE_INITIAL_SDK_INT")) {
                String firstApi = out.getOrDefault("FIRST_API_LEVEL", "");
                if (TextUtils.isEmpty(firstApi)) {
                    String apiLevel = out.getOrDefault("API_LEVEL", "");
                    try {
                        if (!TextUtils.isEmpty(apiLevel) && Integer.parseInt(apiLevel) <= 100) {
                            firstApi = apiLevel;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (!TextUtils.isEmpty(firstApi)) {
                    out.put("DEVICE_INITIAL_SDK_INT", firstApi);
                }
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void putPropIfAbsent(Map<String, String> out, String key, String propName) {
        if (out.containsKey(key)) return;
        String val = SystemProperties.get(propName, "").trim();
        if (!TextUtils.isEmpty(val)) {
            out.put(key, val);
        }
    }

    /** Returns YYYYMM board/vendor/llndk api_level if explicitly present, never an SDK int. */
    public static String resolveBoardApiLevel(Map<String, String> pif) {
        if (pif == null) return "";
        String board = pif.getOrDefault("BOARD_API_LEVEL", "").trim();
        if (!board.isEmpty()) return board;
        String api = pif.getOrDefault("API_LEVEL", "").trim();
        if (api.length() == 6) {
            try {
                if (Integer.parseInt(api) >= 200000) return api;
            } catch (NumberFormatException ignored) {
            }
        }
        return "";
    }

    /** Parses `YYYY-MM-DD` (or `YYYY-MM`) to UTC epoch seconds at 00:00:00 UTC, or -1 if invalid. */
    static long parsePatchDateUtcSeconds(String value) {
        if (TextUtils.isEmpty(value)) return -1L;
        String[] parts = value.trim().split("-");
        if (parts.length != 2 && parts.length != 3) return -1L;
        try {
            int year = Integer.parseInt(parts[0]);
            int month = Integer.parseInt(parts[1]);
            int day = parts.length == 3 ? Integer.parseInt(parts[2]) : 1;
            if (year < 1970 || year > 9999 || month < 1 || month > 12 || day < 1 || day > 31) {
                return -1L;
            }
            long y = year - (month <= 2 ? 1 : 0);
            long era = Math.floorDiv(y, 400L);
            long yoe = y - era * 400L;
            long doy = (153L * (month + (month > 2 ? -3 : 9)) + 2L) / 5L + day - 1L;
            long doe = yoe * 365L + yoe / 4L - yoe / 100L + doy;
            long days = era * 146097L + doe - 719468L;
            return days >= 0L ? days * 86400L : -1L;
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    /** Parses numeric release string ("16", "16.1", "14.0.1") -> major*10000 + minor*100 + sub. */
    public static Integer parseVersionNumber(String rel) {
        if (rel == null) return null;
        String trimmed = rel.trim();
        if (trimmed.isEmpty()) return null;
        try {
            String[] parts = trimmed.split("\\.");
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            int sub = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
            return major * 10000 + minor * 100 + sub;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Infers OS version from Build ID when RELEASE is a codename (e.g. "CANARY", "Baklava"). */
    public static Integer inferVersionFromBuildId(String buildId) {
        if (buildId == null) return null;
        String id = buildId.trim();
        if (id.isEmpty()) return null;

        // Android 18: Trunk Stable DP2 / DP3 / DP4 (DP1 is Android 17 QPR Beta, like CP1=16, BP1=15)
        if (id.startsWith("DP2") || id.startsWith("DP3") || id.startsWith("DP4")) {
            return 180000;
        }
        // Android 17: Trunk Stable CP2 / CP3 / CP4 / DP1
        if (id.startsWith("CP2") || id.startsWith("CP3")
                || id.startsWith("CP4") || id.startsWith("DP1")) {
            return 170000;
        }
        if (id.startsWith("ZP11.")) {
            // Rolling Android Canary: ZP11.25* = Android 16 (2025), ZP11.26* = Android 17 (2026)+.
            if (id.length() >= 7 && Character.isDigit(id.charAt(5)) && Character.isDigit(id.charAt(6))) {
                int yy = (id.charAt(5) - '0') * 10 + (id.charAt(6) - '0');
                if (yy >= 26) return (yy - 9) * 10000;
            }
            return 160000;
        }
        if (id.startsWith("BP2") || id.startsWith("BP3")
                || id.startsWith("BP4") || id.startsWith("BD") || id.startsWith("CP1")) {
            return 160000;
        }
        if (id.startsWith("AP3") || id.startsWith("AP4")
                || id.startsWith("AD") || id.startsWith("BP1")) {
            return 150000;
        }
        if (id.startsWith("AP1") || id.startsWith("AP2")) {
            return 140000;
        }

        // Standard OEM build ID prefixes (U=14, T=13, S=12, R=11, Q=10)
        switch (id.charAt(0)) {
            case 'U': return 140000;
            case 'T': return 130000;
            case 'S': return 120000;
            case 'R': return 110000;
            case 'Q': return 100000;
            default: return null;
        }
    }

    /**
     * Expands FINGERPRINT (brand/product/device:release/id/incremental:type/tags) into its
     * constituent Build and Build.VERSION fields when not explicitly specified in the PIF config.
     * Prevents GMS/DroidGuard cant.java from cross-checking a user/release-keys fingerprint
     * against a userdebug/test-keys Build.TYPE/TAGS.
     */
    private static void deriveFieldsFromFingerprint(Map<String, String> out,
            String platformRelease) {
        String fp = out.get("FINGERPRINT");
        if (fp == null) return;
        int colon = fp.indexOf(':');
        if (colon < 0) return;
        String[] head = fp.substring(0, colon).split("/");
        String[] rest = fp.substring(colon + 1).split("/");
        if (rest.length < 4) return;
        String[] incrementalAndType = rest[2].split(":", 2);
        if (incrementalAndType.length != 2) return;
        if (head.length == 3) {
            out.putIfAbsent("BRAND", head[0]);
            out.putIfAbsent("PRODUCT", head[1]);
            out.putIfAbsent("DEVICE", head[2]);
        }
        out.putIfAbsent("RELEASE", rest[0]);
        out.putIfAbsent("ID", rest[1]);
        out.putIfAbsent("INCREMENTAL", incrementalAndType[0]);
        out.putIfAbsent("TYPE", incrementalAndType[1]);
        out.putIfAbsent("TAGS", rest[3]);
        // Codename fingerprint (":CANARY/"): heal a missing, codename or stale RELEASE
        // (legacy cached profiles carry "16" while the device runs 17).
        String healed = healedCodenameRelease(fp, out.get("RELEASE"), out.get("ID"),
                platformRelease);
        if (healed != null) {
            out.put("RELEASE", healed);
            return;
        }
        String rel = out.get("RELEASE");
        if (parseVersionNumber(rel) == null) {
            Integer inferred = inferVersionFromBuildId(out.get("ID"));
            if (inferred != null && inferred > 0) {
                out.put("RELEASE", String.valueOf(inferred / 10000));
            }
        }
    }

    /** Release segment of FINGERPRINT (brand/product/device:RELEASE/id/...), or null. */
    static String fingerprintRelease(String fp) {
        if (fp == null) return null;
        int colon = fp.indexOf(':');
        if (colon < 0) return null;
        int slash = fp.indexOf('/', colon + 1);
        if (slash < 0) return null;
        String rel = fp.substring(colon + 1, slash).trim();
        return rel.isEmpty() ? null : rel;
    }

    /** Build ID segment of FINGERPRINT (…:release/ID/incremental:…), or null. */
    private static String fingerprintBuildId(String fp) {
        if (fp == null) return null;
        int colon = fp.indexOf(':');
        if (colon < 0) return null;
        String[] rest = fp.substring(colon + 1).split("/");
        if (rest.length < 2) return null;
        String id = rest[1].trim();
        return id.isEmpty() ? null : id;
    }

    /**
     * Returns the RELEASE a profile must carry when its FINGERPRINT has a non-numeric
     * release segment (":CANARY/", ":Baklava/") and {@code current} is missing, non-numeric,
     * or a different major than the inferred one; null when {@code current} is fine as is
     * (numeric fingerprint release, matching major, or nothing inferable).
     */
    static String healedCodenameRelease(String fp, String current, String buildId,
            String platformRelease) {
        String fpRel = fingerprintRelease(fp);
        if (fpRel == null || parseVersionNumber(fpRel) != null) return null;
        String id = (buildId == null || buildId.trim().isEmpty()) ? fingerprintBuildId(fp) : buildId;
        String inferred = inferReleaseFromFingerprintOrPlatform(fpRel, id, platformRelease);
        if (inferred == null) return null;
        Integer cur = parseVersionNumber(current);
        if (cur != null && cur / 10000 == Integer.parseInt(inferred)) return null;
        return inferred;
    }

    /**
     * Major Android release for a codename fingerprint release segment. Named dessert
     * codenames map to their fixed release. "CANARY" (and unknown codenames) is a rolling
     * channel that is never behind the newest stable release, so it resolves to the larger of
     * the build-ID inference and the device's own platform release: a ZP11.* Canary cached as
     * "16" becomes "17" on an Android 17 device. Returns null when nothing is inferable.
     */
    public static String inferReleaseFromFingerprintOrPlatform(String fpRelease, String buildId,
            String platformRelease) {
        Integer named = releaseForCodename(fpRelease);
        if (named != null) return String.valueOf(named);
        Integer fromId = inferVersionFromBuildId(buildId);
        Integer platform = parseVersionNumber(platformRelease);
        int idMajor = fromId != null ? fromId / 10000 : 0;
        int platformMajor = platform != null ? platform / 10000 : 0;
        int best = Math.max(idMajor, platformMajor);
        return best > 0 ? String.valueOf(best) : null;
    }

    private static Integer releaseForCodename(String codename) {
        if (codename == null) return null;
        switch (codename.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "cinnamonbun": return 17;
            case "baklava": return 16;
            case "vanillaicecream": return 15;
            case "upsidedowncake": return 14;
            case "tiramisu": return 13;
            default: return null;
        }
    }

    private static void applyProfile(Map<String, String> profile, String[] keys) {
        for (String k : keys) {
            String v = profile.get(k);
            if (v != null) setProp(k, v);
        }
    }

    private static int getInt(Context ctx, String key, int def) {
        try {
            int v = Settings.Secure.getInt(ctx.getContentResolver(), key, Integer.MIN_VALUE);
            if (v != Integer.MIN_VALUE) return v;
        } catch (Throwable ignored) {
        }
        // Fall back to vendor persist defaults (see vendor/yasvara/spoof).
        try {
            String persist = persistFor(key);
            if (persist != null) {
                return SystemProperties.getInt(persist, def);
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    private static String persistFor(String key) {
        if (KEY_PIF_ENABLED.equals(key)) return YasvaraIntegrityContract.PROP_PIF_ENABLED;
        if (KEY_PHOTOS_SPOOF.equals(key)) return YasvaraIntegrityContract.PROP_PHOTOS_SPOOF;
        if (KEY_SNAP_SPOOF.equals(key)) return YasvaraIntegrityContract.PROP_SNAP_SPOOF;
        if (YasvaraTrickyStore.KEY_ENABLED.equals(key)) {
            return YasvaraIntegrityContract.PROP_TRICKY_ENABLED;
        }
        return null;
    }

    private static String readFallback() {
        try (BufferedReader r = new BufferedReader(
                new FileReader(YasvaraIntegrityContract.PIF_FALLBACK_PATH))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line);
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isStealthEnabled() {
        try {
            return "user".equals(SystemProperties.get("ro.build.type", ""));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Aligns Zygote-cached {@link Build} userdebug/debuggable/incremental fields for app,
     * AppZygote, and isolated processes when stealth is active. Zero IPC; idempotent O(1) check.
     */
    public static void alignUserBuildFieldsIfNeeded() {
        try {
            if (UserHandle.getAppId(Process.myUid()) >= Process.FIRST_APPLICATION_UID
                    && (Build.IS_USERDEBUG || Build.IS_ENG || Build.IS_DEBUGGABLE
                            || !"android-build".equals(Build.USER)
                            || !"android-build".equals(Build.HOST)
                            || "eng".equals(Build.VERSION.INCREMENTAL)
                            || (Build.VERSION.INCREMENTAL != null
                                    && Build.VERSION.INCREMENTAL.startsWith("eng.")))
                    && isStealthEnabled()) {
                alignUserBuildFields();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void alignUserBuildFields() {
        setProp("USER", "android-build");
        setProp("HOST", "android-build");
        setProp("TYPE", "user");
        setProp("TAGS", "release-keys");
        setProp("IS_USER", Boolean.TRUE);
        setProp("IS_USERDEBUG", Boolean.FALSE);
        setProp("IS_ENG", Boolean.FALSE);
        setProp("IS_DEBUGGABLE", Boolean.FALSE);
        final String curInc = Build.VERSION.INCREMENTAL;
        if ("eng".equals(curInc) || (curInc != null && curInc.startsWith("eng."))) {
            final String normInc = SystemProperties.get("ro.build.version.incremental", "");
            if (!normInc.isEmpty() && !normInc.equals(curInc)) {
                setProp("INCREMENTAL", normInc);
            }
        }
    }

    /**
     * Aligns collector Build fields with the ROM's own stock {@link Build#FINGERPRINT} and any
     * global TrickyStore patch override when PIF is disabled (no Pixel spoof), eliminating custom
     * builder USER/HOST leaks and Build.ID / INCREMENTAL / RELEASE / SECURITY_PATCH drift.
     */
    private static void alignStockCollectorFields(Context context, boolean downgradeSdk) {
        setProp("USER", "android-build");
        setProp("HOST", "android-build");
        setProp("TYPE", "user");
        setProp("TAGS", "release-keys");
        try {
            final String fp = Build.FINGERPRINT;
            if (!TextUtils.isEmpty(fp)) {
                int colon = fp.indexOf(':');
                if (colon > 0) {
                    String[] head = fp.substring(0, colon).split("/");
                    if (head.length >= 2 && !head[1].isEmpty()) {
                        sStockFlavor = head[1] + "-user";
                    }
                    String[] rest = fp.substring(colon + 1).split("/");
                    if (rest.length >= 4) {
                        String[] incType = rest[2].split(":", 2);
                        if (incType.length == 2) {
                            if (parseVersionNumber(rest[0]) != null) {
                                setProp("RELEASE", rest[0]);
                                if (downgradeSdk) {
                                    alignSdkToRelease(rest[0]);
                                }
                            }
                            if (!rest[1].isEmpty()) {
                                setProp("ID", rest[1]);
                                setProp("DISPLAY", rest[1]);
                            }
                            if (!incType[0].isEmpty()) setProp("INCREMENTAL", incType[0]);
                            sStockAligned = true;
                        }
                    }
                }
            }
            // Read TrickyStore patch override from Settings.Secure (supports both plain YYYY-MM-DD
            // and JSON map {"pkg":"YYYY-MM-DD","*":"YYYY-MM-DD"} written by Laras); fall back to
            // ro.build.version.security_patch which Bionic aligned to K_PATCH_OVERRIDE_PROP.
            String patchOverride = "";
            if (context != null) {
                try {
                    String raw = Settings.Secure.getString(
                            context.getContentResolver(), KEY_PATCH_OVERRIDE);
                    patchOverride = resolvePatchOverrideValue(raw, context.getPackageName());
                } catch (Throwable ignored) {
                }
            }
            if (patchOverride.isEmpty()) {
                String bionicSp = SystemProperties.get("ro.build.version.security_patch", "").trim();
                if (!bionicSp.isEmpty() && !bionicSp.equals(Build.VERSION.SECURITY_PATCH)) {
                    patchOverride = bionicSp;
                }
            }
            if (!patchOverride.isEmpty()) {
                setProp("SECURITY_PATCH", patchOverride);
                sStockPatchOverride = patchOverride;
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Aligns {@code RELEASE_OR_CODENAME} / {@code RELEASE_OR_PREVIEW_DISPLAY} with the active
     * fingerprint release without downgrading {@code Build.VERSION.SDK_INT} / {@code SDK_INT_FULL}
     * below the host platform (downgrading SDK_INT 37 -> 36 breaks DroidGuard on Android 17).
     */
    private static void alignSdkToRelease(String release) {
        sSpoofedSdk = null;
        sSpoofedSdkFull = null;
        if (TextUtils.isEmpty(release)) return;
        final String rel = release.trim();
        setProp("RELEASE_OR_CODENAME", rel);
        setProp("RELEASE_OR_PREVIEW_DISPLAY", rel);
    }

    private static String resolvePatchOverrideValue(String raw, String packageName) {
        if (TextUtils.isEmpty(raw)) return "";
        final String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        if (!trimmed.startsWith("{")) return trimmed;
        try {
            JSONObject obj = new JSONObject(trimmed);
            if (!TextUtils.isEmpty(packageName)) {
                String perPkg = obj.optString(packageName, "").trim();
                if (!perPkg.isEmpty()) return perPkg;
            }
            return obj.optString("*", "").trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    static void setProp(String key, Object value) {
        try {
            Class<?> owner = Build.class;
            for (String k : VERSION_KEYS) {
                if (k.equals(key)) {
                    owner = Build.VERSION.class;
                    break;
                }
            }
            Field f = owner.getDeclaredField(key);
            f.setAccessible(true);
            Class<?> type = f.getType();
            if (type == String.class) {
                f.set(null, String.valueOf(value));
            } else if (type == boolean.class || type == Boolean.class) {
                f.setBoolean(null, value instanceof Boolean
                        ? (Boolean) value : Boolean.parseBoolean(String.valueOf(value)));
            } else if (type == int.class || type == Integer.class) {
                f.setInt(null, Integer.parseInt(String.valueOf(value)));
            } else if (type == long.class || type == Long.class) {
                f.setLong(null, Long.parseLong(String.valueOf(value)));
            }
            f.setAccessible(false);
        } catch (Throwable t) {
            Log.w(TAG, "setProp " + key + " failed", t);
        }
    }
}