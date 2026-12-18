/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-FileCopyrightText: Paranoid Android
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.yasvara.pentas;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.hardware.display.AmbientDisplayConfiguration;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.IServiceCallback;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;
import android.view.Display;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * In-process system_server bridge for vendor display color mode, DisplayFeature controls,
 * single-tap-to-wake, and touch panel orientation relay. Replaces the persistent XiaomiParts
 * APK and Pentas's TouchOrientationRelay with zero extra ART process overhead.
 *
 * Every hardware hook probes availability first and silently no-ops on devices
 * that do not ship the corresponding Xiaomi HAL or touch sysfs node.
 */
final class DeviceDisplayTouchBridge {

    private static final String TAG = "YasvaraDisplayTouch";

    // vendor.xiaomi.hardware.displayfeature_aidl.IDisplayFeature
    private static final String DISPLAY_FEATURE_SERVICE =
            "vendor.xiaomi.hardware.displayfeature_aidl.IDisplayFeature/default";
    private static final String DISPLAY_FEATURE_DESC =
            "vendor.xiaomi.hardware.displayfeature_aidl.IDisplayFeature";
    private static final int TRANSACT_SET_FEATURE = IBinder.FIRST_CALL_TRANSACTION + 6; // 7

    // Hardware-verified IDisplayFeature case IDs (onyx)
    private static final int CASE_EYECARE = 3;
    private static final int CASE_HDR = 10;
    private static final int CASE_SUNLIGHT_SCREEN = 12;
    private static final int EXPERT_MODE = 26;
    private static final int EXPERT_VALUE = 0;
    private static final int EXPERT_COOKIE = 10;
    private static final int EXPERT_COOKIE_GAMUT = 0;
    private static final int EXPERT_COOKIE_R = 1;
    private static final int EXPERT_COOKIE_G = 2;
    private static final int EXPERT_COOKIE_B = 3;
    private static final int EXPERT_COOKIE_HUE = 4;
    private static final int EXPERT_COOKIE_SATURATION = 5;
    private static final int EXPERT_COOKIE_VALUE = 6;
    private static final int EXPERT_COOKIE_CONTRAST = 7;
    private static final int EXPERT_COOKIE_GAMMA = 8;
    private static final int EXPERT_COOKIE_RESTORE = 9;
    private static final int EXPERT_COOKIE_DISABLE = 11;
    private static final int CASE_PAPER_MODE = 31;
    private static final int CASE_DARK_MODE = 38;
    private static final int CASE_RHYTHMIC_EYECARE = 54;
    private static final int CASE_DYN_ELVSS = 61;
    private static final int CASE_PU_MODE = 66;
    private static final int CASE_VIDLE = 68;
    private static final int CASE_GAME_CONTRAST = 70;

    // Settings.System keys for DisplayFeature controls (shared with Laras & Pentas)
    private static final String KEY_EXPERT_ENABLED = "df_expert_enabled";
    private static final String KEY_EXPERT_GAMUT = "df_expert_gamut";
    private static final String KEY_EXPERT_R = "df_expert_r";
    private static final String KEY_EXPERT_G = "df_expert_g";
    private static final String KEY_EXPERT_B = "df_expert_b";
    private static final String KEY_EXPERT_HUE = "df_expert_hue";
    private static final String KEY_EXPERT_SATURATION = "df_expert_saturation";
    private static final String KEY_EXPERT_VALUE = "df_expert_value";
    private static final String KEY_EXPERT_CONTRAST = "df_expert_contrast";
    private static final String KEY_EXPERT_GAMMA = "df_expert_gamma";

    private static final String KEY_HBM_ENABLED = "hbm_force_enabled";

    private static final String KEY_EYECARE_MODE = "df_eyecare_mode";
    private static final String KEY_EYECARE_STRENGTH = "df_eyecare_strength";
    private static final int EYECARE_OFF = 0;
    private static final int EYECARE_CLASSIC = 1;
    private static final int EYECARE_PAPER = 2;
    private static final int EYECARE_RHYTHMIC = 3;
    private static final int EYECARE_STRENGTH_MIN = 50;
    private static final int EYECARE_STRENGTH_MAX = 255;
    private static final int EYECARE_STRENGTH_DEFAULT = 91;

    private static final String KEY_GAME_CONTRAST = "df_game_contrast";
    private static final String KEY_SDR2HDR = "df_sdr2hdr";

    private static final String KEY_DARK_MODE = "df_dark_mode";
    private static final String KEY_DYN_ELVSS = "df_dyn_elvss";
    private static final String KEY_VIDLE = "df_vidle";
    private static final String KEY_PU_MODE = "df_pu_mode";

    private static final String PROP_SF_NATIVE_MODE = "persist.sys.sf.native_mode";
    private static final int VENDOR_COLOR_MODE_MIN = 256;
    private static final int VENDOR_COLOR_MODE_MAX = 511;
    private static final int DEFAULT_COLOR_MODE =
            SystemProperties.getInt(PROP_SF_NATIVE_MODE, 0);

    // Single-tap-to-wake
    private static final String KEY_SINGLE_TAP_TO_WAKE = "single_tap_to_wake";
    private static final String NODE_SINGLE_TAP_TO_WAKE =
            "/sys/class/touch/touch_dev/single_tap_to_wake";

    // vendor.xiaomi.hw.touchfeature.ITouchFeature
    private static final String TOUCH_FEATURE_SERVICE =
            "vendor.xiaomi.hw.touchfeature.ITouchFeature/default";
    private static final String TOUCH_FEATURE_DESC =
            "vendor.xiaomi.hw.touchfeature.ITouchFeature";
    private static final int TRANSACT_SET_TOUCH_MODE = 9;
    private static final int MODE_PANEL_ORIENTATION = 8;

    private final Context mContext;
    private final Handler mHandler;
    private final AmbientDisplayConfiguration mAmbientConfig;

    private boolean mHasDisplayFeature;
    private boolean mHasWakeGesture;
    private boolean mHasTouchFeature;

    @Nullable private volatile IBinder mDisplayFeatureBinder;
    @Nullable private volatile IBinder mTouchFeatureBinder;
    private boolean mIsDozing;
    private int mLastRotation = -1;

    // Applied state tracking so default/AOSP boot stays completely untouched
    private boolean mExpertApplied;
    private boolean mSunlightApplied;
    private int mEyeCareAppliedMode = EYECARE_OFF;
    private boolean mGameContrastApplied;
    private boolean mSdr2HdrApplied;
    private boolean mDarkModeApplied;
    private boolean mDynElvssApplied;
    private boolean mVidleApplied;
    private boolean mPuModeApplied;

    private static final long EXPERT_DEBOUNCE_MS = 32L;

    private final Runnable mRestoreColorRunnable = this::applyAllDisplayFeatures;
    private final Runnable mApplyExpertRunnable = this::applyExpertMode;

    private final IServiceCallback mDisplayFeatureRegCb = new IServiceCallback.Stub() {
        @Override
        public void onRegistration(String name, IBinder binder) {
            if (binder == null) return;
            mHandler.post(() -> {
                if (!binder.isBinderAlive()) return;
                mDisplayFeatureBinder = Binder.allowBlocking(binder);
                linkDeath(binder, true);
                applyAllDisplayFeatures();
            });
        }
    };

    private final IServiceCallback mTouchFeatureRegCb = new IServiceCallback.Stub() {
        @Override
        public void onRegistration(String name, IBinder binder) {
            if (binder == null) return;
            mHandler.post(() -> {
                if (!binder.isBinderAlive()) return;
                mTouchFeatureBinder = Binder.allowBlocking(binder);
                linkDeath(binder, false);
                pushTouchOrientation(true);
            });
        }
    };

    DeviceDisplayTouchBridge(@NonNull Context context, @NonNull Handler handler) {
        mContext = context;
        mHandler = handler;
        mAmbientConfig = new AmbientDisplayConfiguration(context);
    }

    /** Called once on {@code mHandler} during PentasService startup. */
    void start() {
        final ContentResolver cr = mContext.getContentResolver();

        // 1. Display color mode & DisplayFeature controls (IDisplayFeature AIDL)
        mHasDisplayFeature = ServiceManager.isDeclared(DISPLAY_FEATURE_SERVICE)
                || ServiceManager.checkService(DISPLAY_FEATURE_SERVICE) != null;
        if (mHasDisplayFeature) {
            // Clear transient per-session DisplayFeature keys left over from a prior crash/reboot.
            clearTransientSessionFeatures(ActivityManager.getCurrentUser());
            final ContentObserver dfObserver = new ContentObserver(mHandler) {
                @Override
                public void onChange(boolean selfChange, @Nullable Uri uri) {
                    onDisplayFeatureSettingChanged(uri != null ? uri.toString() : "");
                }
            };
            final String[] dfKeys = {
                Settings.System.DISPLAY_COLOR_MODE,
                KEY_EXPERT_ENABLED, KEY_EXPERT_GAMUT,
                KEY_EXPERT_R, KEY_EXPERT_G, KEY_EXPERT_B,
                KEY_EXPERT_HUE, KEY_EXPERT_SATURATION, KEY_EXPERT_VALUE,
                KEY_EXPERT_CONTRAST, KEY_EXPERT_GAMMA,
                KEY_HBM_ENABLED,
                KEY_EYECARE_MODE, KEY_EYECARE_STRENGTH,
                KEY_GAME_CONTRAST, KEY_SDR2HDR,
                KEY_DARK_MODE, KEY_DYN_ELVSS, KEY_VIDLE, KEY_PU_MODE,
            };
            for (String key : dfKeys) {
                cr.registerContentObserver(
                        Settings.System.getUriFor(key), false, dfObserver, UserHandle.USER_ALL);
            }
            try {
                ServiceManager.registerForNotifications(
                        DISPLAY_FEATURE_SERVICE, mDisplayFeatureRegCb);
            } catch (Exception e) {
                Slog.w(TAG, "registerForNotifications(IDisplayFeature) failed", e);
            }
            applyAllDisplayFeatures();
        }

        // 2. Single-tap-to-wake (touch driver sysfs node)
        mHasWakeGesture = new File(NODE_SINGLE_TAP_TO_WAKE).exists();
        if (mHasWakeGesture) {
            cr.registerContentObserver(
                    Settings.Secure.getUriFor(KEY_SINGLE_TAP_TO_WAKE),
                    false,
                    new ContentObserver(mHandler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            applySingleTapToWake();
                        }
                    },
                    UserHandle.USER_ALL);
            applySingleTapToWake();
        }

        // 3. Touch panel orientation relay (ITouchFeature AIDL)
        mHasTouchFeature = ServiceManager.isDeclared(TOUCH_FEATURE_SERVICE)
                || ServiceManager.checkService(TOUCH_FEATURE_SERVICE) != null;
        if (mHasTouchFeature) {
            try {
                ServiceManager.registerForNotifications(
                        TOUCH_FEATURE_SERVICE, mTouchFeatureRegCb);
            } catch (Exception e) {
                Slog.w(TAG, "registerForNotifications(ITouchFeature) failed", e);
            }
            pushTouchOrientation(true);
        }
    }

    /** Called on {@code mHandler} on ACTION_SCREEN_ON / ACTION_SCREEN_OFF. */
    void onScreenStateChanged(boolean screenOn) {
        if (!mHasDisplayFeature) return;
        if (isSurfaceFlingerVendorColorOwner()) {
            // SurfaceFlinger/SDM owns the vendor render intent on the DSPP/PCC/LUT.
            // Do not force IDisplayFeature STANDARD (ppMode 257) on Doze/AOD.
            mIsDozing = false;
            mHandler.removeCallbacks(mRestoreColorRunnable);
            return;
        }
        if (screenOn) {
            if (mIsDozing) {
                mIsDozing = false;
                mHandler.removeCallbacks(mRestoreColorRunnable);
                mHandler.postDelayed(mRestoreColorRunnable, 100L);
            }
        } else {
            final int user = ActivityManager.getCurrentUser();
            if (!mAmbientConfig.alwaysOnEnabled(user)) {
                mIsDozing = false;
                return;
            }
            final ContentResolver cr = mContext.getContentResolver();
            final int colorMode = Settings.System.getIntForUser(
                    cr, Settings.System.DISPLAY_COLOR_MODE, DEFAULT_COLOR_MODE, user);
            final boolean expertEnabled = Settings.System.getIntForUser(
                    cr, KEY_EXPERT_ENABLED, 0, user) == 1;
            mIsDozing = true;
            mHandler.removeCallbacks(mRestoreColorRunnable);
            mHandler.removeCallbacks(mApplyExpertRunnable);
            if (colorMode >= VENDOR_COLOR_MODE_MIN || expertEnabled) {
                // Standard mode in AOD avoids illuminating black OLED pixels.
                // Never clobber AOSP modes (0..3).
                setDisplayFeature(2, 2, 255); // STANDARD
            }
        }
    }

    /** Clears transient per-session DisplayFeature keys so they cannot get stuck ON. */
    void clearTransientSessionFeatures(int userId) {
        if (!mHasDisplayFeature) return;
        final ContentResolver cr = mContext.getContentResolver();
        try {
            if (Settings.System.getIntForUser(cr, KEY_GAME_CONTRAST, 0, userId) != 0) {
                Settings.System.putIntForUser(cr, KEY_GAME_CONTRAST, 0, userId);
            }
            if (Settings.System.getIntForUser(cr, KEY_SDR2HDR, 0, userId) != 0) {
                Settings.System.putIntForUser(cr, KEY_SDR2HDR, 0, userId);
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Failed to clear transient DisplayFeature session keys", e);
        }
    }

    /** Called on {@code mHandler} from PentasService's DisplayListener. */
    void onDisplayChanged() {
        if (mHasTouchFeature) {
            pushTouchOrientation(false);
        }
    }

    /** Called on {@code mHandler} on ACTION_USER_SWITCHED / ACTION_USER_UNLOCKED. */
    void onUserChanged() {
        if (mHasDisplayFeature) applyAllDisplayFeatures();
        if (mHasWakeGesture) applySingleTapToWake();
    }

    // ── Display Color Mode & DisplayFeature Controls ────────────────────────

    private boolean isSurfaceFlingerVendorColorOwner() {
        final int sfNativeMode = SystemProperties.getInt(PROP_SF_NATIVE_MODE, 0);
        return sfNativeMode >= VENDOR_COLOR_MODE_MIN && sfNativeMode <= VENDOR_COLOR_MODE_MAX;
    }

    private boolean isSurfaceFlingerVendorColorOwner(int colorMode) {
        final int sfNativeMode = SystemProperties.getInt(PROP_SF_NATIVE_MODE, 0);
        return sfNativeMode >= VENDOR_COLOR_MODE_MIN
                && sfNativeMode <= VENDOR_COLOR_MODE_MAX
                && sfNativeMode == colorMode;
    }

    private void onDisplayFeatureSettingChanged(@NonNull String uri) {
        if (!mHasDisplayFeature) return;
        if (uri.contains(Settings.System.DISPLAY_COLOR_MODE)) {
            applyCurrentColorMode();
        } else if (uri.contains("df_expert_")) {
            scheduleApplyExpertMode();
        } else if (uri.contains(KEY_HBM_ENABLED)) {
            applyHbmSunlightMode();
        } else if (uri.contains("df_eyecare_")) {
            applyEyeCareMode();
        } else if (uri.contains(KEY_GAME_CONTRAST)) {
            applyGameContrast();
        } else if (uri.contains(KEY_SDR2HDR)) {
            applySdr2Hdr();
        } else if (uri.contains(KEY_DARK_MODE)
                || uri.contains(KEY_DYN_ELVSS)
                || uri.contains(KEY_VIDLE)
                || uri.contains(KEY_PU_MODE)) {
            applyPanelPowerModes();
        } else {
            applyAllDisplayFeatures();
        }
    }

    private void scheduleApplyExpertMode() {
        mHandler.removeCallbacks(mApplyExpertRunnable);
        mHandler.postDelayed(mApplyExpertRunnable, EXPERT_DEBOUNCE_MS);
    }

    private void applyAllDisplayFeatures() {
        if (!mHasDisplayFeature || mIsDozing) return;
        mHandler.removeCallbacks(mApplyExpertRunnable);
        applyCurrentColorMode();
        applyExpertMode();
        applyHbmSunlightMode();
        applyEyeCareMode();
        applyGameContrast();
        applySdr2Hdr();
        applyPanelPowerModes();
    }

    private void applyCurrentColorMode() {
        if (!mHasDisplayFeature || mIsDozing) return;
        final ContentResolver cr = mContext.getContentResolver();
        final int user = ActivityManager.getCurrentUser();
        if (Settings.System.getIntForUser(cr, KEY_EXPERT_ENABLED, 0, user) == 1) {
            // Expert Mode owns DSPP color tuning while active.
            return;
        }
        final int colorMode = Settings.System.getIntForUser(
                cr,
                Settings.System.DISPLAY_COLOR_MODE,
                DEFAULT_COLOR_MODE,
                user);
        if (isSurfaceFlingerVendorColorOwner(colorMode)) {
            // SurfaceFlinger/SDM already programs this vendor render intent; avoid dual DSPP writes.
            return;
        }
        switch (colorMode) {
            case 258: // VIVID
                setDisplayFeature(0, 2, 255);
                break;
            case 256: // SATURATED
                setDisplayFeature(1, 2, 255);
                break;
            case 257: // STANDARD
                setDisplayFeature(2, 2, 255);
                break;
            case 269: // ORIGINAL (expert)
                setDisplayFeature(26, 1, 0);
                setDisplayFeature(EXPERT_MODE, EXPERT_VALUE, EXPERT_COOKIE);
                break;
            case 268: // P3 (expert)
                setDisplayFeature(26, 2, 0);
                setDisplayFeature(EXPERT_MODE, EXPERT_VALUE, EXPERT_COOKIE);
                break;
            case 267: // SRGB (expert)
                setDisplayFeature(26, 3, 0);
                setDisplayFeature(EXPERT_MODE, EXPERT_VALUE, EXPERT_COOKIE);
                break;
            default:
                // Unknown or stock AOSP mode id — leave vendor feature untouched.
                break;
        }
    }

    /** Expert Mode: RGB gain, Gamma, and HSV (Hue/Saturation/Value/Contrast) via case 26. */
    private void applyExpertMode() {
        if (!mHasDisplayFeature || mIsDozing) return;
        final ContentResolver cr = mContext.getContentResolver();
        final int user = ActivityManager.getCurrentUser();
        final boolean enabled = Settings.System.getIntForUser(cr, KEY_EXPERT_ENABLED, 0, user) == 1;
        if (!enabled) {
            if (mExpertApplied) {
                setDisplayFeature(EXPERT_MODE, 0, EXPERT_COOKIE_RESTORE);
                setDisplayFeature(EXPERT_MODE, 0, EXPERT_COOKIE_DISABLE);
                mExpertApplied = false;
                applyCurrentColorMode();
            }
            return;
        }
        final int gamut = clamp(Settings.System.getIntForUser(cr, KEY_EXPERT_GAMUT, 0, user), 0, 3);
        final int r = clamp(Settings.System.getIntForUser(cr, KEY_EXPERT_R, 255, user), 50, 255);
        final int g = clamp(Settings.System.getIntForUser(cr, KEY_EXPERT_G, 255, user), 50, 255);
        final int b = clamp(Settings.System.getIntForUser(cr, KEY_EXPERT_B, 255, user), 50, 255);
        final int hue = clamp(Settings.System.getIntForUser(cr, KEY_EXPERT_HUE, 0, user), -180, 180);
        final int sat = clamp(Settings.System.getIntForUser(cr, KEY_EXPERT_SATURATION, 0, user), -50, 50);
        final int val = clamp(Settings.System.getIntForUser(cr, KEY_EXPERT_VALUE, 0, user), -255, 255);
        final int contrast = clamp(Settings.System.getIntForUser(cr, KEY_EXPERT_CONTRAST, 0, user), -100, 100);
        final int gamma = clamp(Settings.System.getIntForUser(cr, KEY_EXPERT_GAMMA, 220, user), 170, 270);

        setDisplayFeature(EXPERT_MODE, gamut, EXPERT_COOKIE_GAMUT);
        setDisplayFeature(EXPERT_MODE, r, EXPERT_COOKIE_R);
        setDisplayFeature(EXPERT_MODE, g, EXPERT_COOKIE_G);
        setDisplayFeature(EXPERT_MODE, b, EXPERT_COOKIE_B);
        setDisplayFeature(EXPERT_MODE, hue, EXPERT_COOKIE_HUE);
        setDisplayFeature(EXPERT_MODE, sat, EXPERT_COOKIE_SATURATION);
        setDisplayFeature(EXPERT_MODE, val, EXPERT_COOKIE_VALUE);
        setDisplayFeature(EXPERT_MODE, contrast, EXPERT_COOKIE_CONTRAST);
        setDisplayFeature(EXPERT_MODE, gamma, EXPERT_COOKIE_GAMMA);
        setDisplayFeature(EXPERT_MODE, EXPERT_VALUE, EXPERT_COOKIE);
        mExpertApplied = true;
    }

    /**
     * Syncs IDisplayFeature SUNLIGHT_SCREEN_STATE alongside ThermalPolicyBridge's
     * disp_param HBM overdrive write (ThermalPolicyBridge remains sole owner of disp_param).
     */
    private void applyHbmSunlightMode() {
        if (!mHasDisplayFeature) return;
        final int user = ActivityManager.getCurrentUser();
        final boolean enabled = Settings.System.getIntForUser(
                mContext.getContentResolver(), KEY_HBM_ENABLED, 0, user) == 1;
        if (mIsDozing) {
            if (!enabled && mSunlightApplied) {
                setDisplayFeature(CASE_SUNLIGHT_SCREEN, 0, 255);
                mSunlightApplied = false;
            }
            return;
        }
        if (enabled || mSunlightApplied) {
            setDisplayFeature(CASE_SUNLIGHT_SCREEN, enabled ? 1 : 0, 255);
            mSunlightApplied = enabled;
        }
    }

    /** Paper / Rhythmic EyeCare mode and warmth/strength (cases 3, 31, 54). */
    private void applyEyeCareMode() {
        if (!mHasDisplayFeature || mIsDozing) return;
        final ContentResolver cr = mContext.getContentResolver();
        final int user = ActivityManager.getCurrentUser();
        final int mode = clamp(
                Settings.System.getIntForUser(cr, KEY_EYECARE_MODE, EYECARE_OFF, user),
                EYECARE_OFF, EYECARE_RHYTHMIC);
        final int strength = clamp(
                Settings.System.getIntForUser(cr, KEY_EYECARE_STRENGTH, EYECARE_STRENGTH_DEFAULT, user),
                EYECARE_STRENGTH_MIN, EYECARE_STRENGTH_MAX);

        if (mode == EYECARE_OFF) {
            if (mEyeCareAppliedMode != EYECARE_OFF) {
                setDisplayFeature(CASE_RHYTHMIC_EYECARE, 0, 255);
                setDisplayFeature(CASE_PAPER_MODE, 0, 255);
                setDisplayFeature(CASE_EYECARE, 0, 255);
                mEyeCareAppliedMode = EYECARE_OFF;
            }
            return;
        }

        switch (mode) {
            case EYECARE_CLASSIC:
                setDisplayFeature(CASE_RHYTHMIC_EYECARE, 0, 255);
                setDisplayFeature(CASE_PAPER_MODE, 1, 255);
                setDisplayFeature(CASE_EYECARE, strength, 255);
                break;
            case EYECARE_PAPER:
                setDisplayFeature(CASE_RHYTHMIC_EYECARE, 0, 255);
                setDisplayFeature(CASE_PAPER_MODE, 2, 255);
                setDisplayFeature(CASE_EYECARE, strength, 255);
                break;
            case EYECARE_RHYTHMIC:
                setDisplayFeature(CASE_PAPER_MODE, 2, 255);
                setDisplayFeature(CASE_EYECARE, strength, 255);
                setDisplayFeature(CASE_RHYTHMIC_EYECARE, 1, 255);
                break;
            default:
                break;
        }
        mEyeCareAppliedMode = mode;
    }

    /** Hardware DSPP GameContrast (zero GPU overhead, case 70). */
    private void applyGameContrast() {
        if (!mHasDisplayFeature || mIsDozing) return;
        final int user = ActivityManager.getCurrentUser();
        final boolean enabled = Settings.System.getIntForUser(
                mContext.getContentResolver(), KEY_GAME_CONTRAST, 0, user) == 1;
        if (enabled || mGameContrastApplied) {
            setDisplayFeature(CASE_GAME_CONTRAST, CASE_GAME_CONTRAST, enabled ? 1 : 0);
            mGameContrastApplied = enabled;
        }
    }

    /** Hardware DSPP SDR-to-HDR tone-mapping (zero GPU overhead, case 10). */
    private void applySdr2Hdr() {
        if (!mHasDisplayFeature || mIsDozing) return;
        final int user = ActivityManager.getCurrentUser();
        final boolean enabled = Settings.System.getIntForUser(
                mContext.getContentResolver(), KEY_SDR2HDR, 0, user) == 1;
        if (enabled || mSdr2HdrApplied) {
            setDisplayFeature(CASE_HDR, enabled ? 1 : 0, 255);
            mSdr2HdrApplied = enabled;
        }
    }

    /** Panel power & display modes: Dark Mode (38), DynElvss (61), Vidle (68), PUMode (66). */
    private void applyPanelPowerModes() {
        if (!mHasDisplayFeature || mIsDozing) return;
        final ContentResolver cr = mContext.getContentResolver();
        final int user = ActivityManager.getCurrentUser();

        final boolean darkMode = Settings.System.getIntForUser(cr, KEY_DARK_MODE, 0, user) == 1;
        if (darkMode || mDarkModeApplied) {
            setDisplayFeature(CASE_DARK_MODE, darkMode ? 1 : 0, 0);
            mDarkModeApplied = darkMode;
        }

        final boolean dynElvss = Settings.System.getIntForUser(cr, KEY_DYN_ELVSS, 0, user) == 1;
        if (dynElvss || mDynElvssApplied) {
            setDisplayFeature(CASE_DYN_ELVSS, dynElvss ? 1 : 0, 0);
            mDynElvssApplied = dynElvss;
        }

        final boolean vidle = Settings.System.getIntForUser(cr, KEY_VIDLE, 0, user) == 1;
        if (vidle || mVidleApplied) {
            setDisplayFeature(CASE_VIDLE, vidle ? 1 : 0, 0);
            mVidleApplied = vidle;
        }

        final boolean puMode = Settings.System.getIntForUser(cr, KEY_PU_MODE, 0, user) == 1;
        if (puMode || mPuModeApplied) {
            setDisplayFeature(CASE_PU_MODE, puMode ? 1 : 0, 0);
            mPuModeApplied = puMode;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    @Nullable
    private IBinder getDisplayFeatureBinder() {
        IBinder b = mDisplayFeatureBinder;
        if (b != null && b.isBinderAlive()) return b;
        b = ServiceManager.checkService(DISPLAY_FEATURE_SERVICE);
        if (b == null) {
            mDisplayFeatureBinder = null;
            return null;
        }
        b = Binder.allowBlocking(b);
        mDisplayFeatureBinder = b;
        linkDeath(b, true);
        return b;
    }

    private void setDisplayFeature(int mode, int value, int cookie) {
        final IBinder binder = getDisplayFeatureBinder();
        if (binder == null) return;
        final Parcel data = Parcel.obtain();
        final Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DISPLAY_FEATURE_DESC);
            data.writeInt(0); // displayId
            data.writeInt(mode);
            data.writeInt(value);
            data.writeInt(cookie);
            binder.transact(TRANSACT_SET_FEATURE, data, reply, 0);
            reply.readException();
        } catch (RemoteException e) {
            mDisplayFeatureBinder = null;
            Slog.w(TAG, "IDisplayFeature.setFeature(" + mode + "," + value + "," + cookie
                    + ") failed", e);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    // ── Single-Tap-to-Wake ──────────────────────────────────────────────────

    private void applySingleTapToWake() {
        final int user = ActivityManager.getCurrentUser();
        final boolean enabled = Settings.Secure.getIntForUser(
                mContext.getContentResolver(), KEY_SINGLE_TAP_TO_WAKE, 0, user) != 0;
        try (FileOutputStream fos = new FileOutputStream(NODE_SINGLE_TAP_TO_WAKE)) {
            fos.write((enabled ? "1" : "0").getBytes(StandardCharsets.US_ASCII));
        } catch (IOException e) {
            Slog.w(TAG, "Failed to write " + NODE_SINGLE_TAP_TO_WAKE, e);
        }
    }

    // ── Touch Panel Orientation Relay ───────────────────────────────────────

    @Nullable
    private IBinder getTouchFeatureBinder() {
        IBinder b = mTouchFeatureBinder;
        if (b != null && b.isBinderAlive()) return b;
        b = ServiceManager.checkService(TOUCH_FEATURE_SERVICE);
        if (b == null) {
            mTouchFeatureBinder = null;
            return null;
        }
        b = Binder.allowBlocking(b);
        mTouchFeatureBinder = b;
        linkDeath(b, false);
        return b;
    }

    private void pushTouchOrientation(boolean force) {
        final DisplayManager dm = mContext.getSystemService(DisplayManager.class);
        final Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (d == null) return;
        final int rotation = d.getRotation();
        if (!force && rotation == mLastRotation) return;

        final IBinder binder = getTouchFeatureBinder();
        if (binder == null) return;

        final Parcel data = Parcel.obtain();
        final Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TOUCH_FEATURE_DESC);
            data.writeInt(0); // primary display
            data.writeInt(MODE_PANEL_ORIENTATION);
            data.writeInt(rotation);
            binder.transact(TRANSACT_SET_TOUCH_MODE, data, reply, 0);
            reply.readException();
            final int rc = reply.readInt();
            if (rc == 0) {
                mLastRotation = rotation;
            } else {
                Slog.w(TAG, "ITouchFeature orientation=" + rotation + " failed rc=" + rc);
            }
        } catch (RemoteException e) {
            mTouchFeatureBinder = null;
            Slog.w(TAG, "ITouchFeature orientation transact failed", e);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void linkDeath(@NonNull IBinder binder, boolean isDisplay) {
        try {
            binder.linkToDeath(() -> mHandler.post(() -> {
                if (isDisplay) {
                    if (mDisplayFeatureBinder == binder) mDisplayFeatureBinder = null;
                } else {
                    if (mTouchFeatureBinder == binder) {
                        mTouchFeatureBinder = null;
                        mLastRotation = -1;
                    }
                }
            }), 0);
        } catch (RemoteException ignored) {
        }
    }
}
