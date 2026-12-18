/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package android.security.yasvara;

import android.annotation.Hide;
import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.ResultReceiver;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.HttpsURLConnection;

/**
 * In-process Play Store bridge that executes the exact same Play Integrity
 * self-test flow used by Play Store Developer Options ("Check integrity"):
 *
 *   1. Requests a fresh Play Integrity token from Play Store's local
 *      {@code IntegrityService} using {@code package.name = "com.android.vending"}
 *      and a {@code "testing-<id>"} nonce.
 *   2. Decodes the token directly via Google Play's FDFE endpoint
 *      ({@code https://android.clients.google.com/fdfe/decodeintegritytoken})
 *      authenticated with Play Store's Google Play OAuth2 token.
 *   3. Returns the real server-decoded labels, Build metadata, and TestId to
 *      privileged ROM callers holding {@code yasvara.permission.WRITE_ATTESTATION}.
 *
 * Registered exclusively inside {@code com.android.vending}'s main process and
 * uses only stable Android Framework + Google Play Core Binder / FDFE wire
 * protocols (zero reflection into obfuscated Vending classes).
 */
@Hide
public final class YasvaraPlayIntegrityBridge {
    private static final String TAG = "YasvaraPIBridge";

    public static final String ACTION_CHECK = "org.yasvara.action.PLAY_INTEGRITY_CHECK";
    public static final String PERMISSION = "yasvara.permission.WRITE_ATTESTATION";

    public static final String EXTRA_RECEIVER = "receiver";
    public static final String EXTRA_TIMEOUT_MS = "timeout_ms";

    public static final int RESULT_OK = 0;
    public static final int RESULT_ERROR = 1;

    public static final String EXTRA_LABELS = "labels";
    public static final String EXTRA_LABELS_RAW = "labels_raw";
    public static final String EXTRA_FINGERPRINT = "fingerprint";
    public static final String EXTRA_BRAND = "brand";
    public static final String EXTRA_DEVICE = "device";
    public static final String EXTRA_MODEL = "model";
    public static final String EXTRA_TEST_ID = "test_id";
    public static final String EXTRA_CHECKED_AT = "checked_at";
    public static final String EXTRA_PLAY_PROTECT_CERT = "play_protect_cert";
    public static final String EXTRA_PLAY_PROTECT_CERT_HEALED = "play_protect_cert_healed";

    public static final String CERT_CERTIFIED = "CERTIFIED";
    public static final String CERT_UNCERTIFIED = "UNCERTIFIED";
    public static final String CERT_UNAVAILABLE = "UNAVAILABLE";

    public static final String EXTRA_ERROR_KIND = "error_kind";
    public static final String EXTRA_ERROR_CODE = "error_code";
    public static final String EXTRA_ERROR_MESSAGE = "error_message";

    public static final String ERR_BUSY = "BUSY";
    public static final String ERR_BIND = "BIND_FAILED";
    public static final String ERR_INTEGRITY_API = "INTEGRITY_API";
    public static final String ERR_NO_ACCOUNT = "NO_ACCOUNT";
    public static final String ERR_AUTH = "AUTH_FAILED";
    public static final String ERR_NETWORK = "NETWORK";
    public static final String ERR_HTTP = "HTTP";
    public static final String ERR_PARSE = "PARSE";
    public static final String ERR_TIMEOUT = "TIMEOUT";

    private static final String PKG_VENDING = "com.android.vending";
    private static final String INTEGRITY_SERVICE_ACTION =
            "com.google.android.play.core.integrityservice.BIND_INTEGRITY_SERVICE";
    private static final String INTEGRITY_SERVICE_CLASS =
            "com.google.android.finsky.integrityservice.IntegrityService";
    private static final String DESCRIPTOR_SERVICE =
            "com.google.android.play.core.integrity.protocol.IIntegrityService";
    private static final String DESCRIPTOR_CALLBACK =
            "com.google.android.play.core.integrity.protocol.IIntegrityServiceCallback";
    private static final int TRANSACTION_REQUEST_TOKEN = 2;
    private static final int TRANSACTION_ON_RESULT = 2;

    private static final String OAUTH_SCOPE =
            "oauth2:https://www.googleapis.com/auth/googleplay";
    private static final String FDFE_DECODE_URL =
            "https://android.clients.google.com/fdfe/decodeintegritytoken";
    private static final Uri GSERVICES_URI =
            Uri.parse("content://com.google.android.gsf.gservices");

    // Matches Play Store's Developer Settings test-ID alphabet (xbt.a).
    private static final String TEST_ID_ALPHABET = "01367acdfghjklnopqsvwxz";
    private static final int TEST_ID_LEN = 22;
    private static final long DEFAULT_TIMEOUT_MS = 25_000L;

    private static final AtomicBoolean sRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean sInFlight = new AtomicBoolean(false);

    private YasvaraPlayIntegrityBridge() {}

    /**
     * Registers the permission-gated check receiver inside {@code com.android.vending}.
     * Safe to call multiple times; registers at most once per process.
     */
    public static void register(Context context) {
        if (context == null || !sRegistered.compareAndSet(false, true)) return;
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        if (!tryRegister(appCtx)) {
            // If ContextImpl was not yet ready during early newApplication, retry on main looper.
            new Handler(Looper.getMainLooper()).post(() -> {
                Context resolved = context.getApplicationContext() != null
                        ? context.getApplicationContext() : context;
                if (!tryRegister(resolved)) {
                    sRegistered.set(false);
                }
            });
        }
    }

    private static boolean tryRegister(Context ctx) {
        try {
            IntentFilter filter = new IntentFilter(ACTION_CHECK);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent == null || !ACTION_CHECK.equals(intent.getAction())) return;
                    ResultReceiver cb = intent.getParcelableExtra(
                            EXTRA_RECEIVER, ResultReceiver.class);
                    if (cb == null) return;
                    long timeoutMs = intent.getLongExtra(EXTRA_TIMEOUT_MS, DEFAULT_TIMEOUT_MS);
                    if (timeoutMs < 5_000L || timeoutMs > 60_000L) {
                        timeoutMs = DEFAULT_TIMEOUT_MS;
                    }
                    if (!sInFlight.compareAndSet(false, true)) {
                        sendError(cb, ERR_BUSY, 0, "Another Play Integrity check is in progress");
                        return;
                    }
                    final Context workerCtx = c.getApplicationContext() != null
                            ? c.getApplicationContext() : c;
                    final long finalTimeout = timeoutMs;
                    Thread t = new Thread(() -> {
                        try {
                            executeCheck(workerCtx, cb, finalTimeout);
                        } catch (Throwable tr) {
                            Log.w(TAG, "Play Integrity bridge failed", tr);
                            sendError(cb, ERR_NETWORK, -1,
                                    tr.getMessage() != null ? tr.getMessage()
                                            : tr.getClass().getSimpleName());
                        } finally {
                            sInFlight.set(false);
                        }
                    }, "yasvara-pi-check");
                    t.setDaemon(true);
                    t.start();
                }
            };
            ctx.registerReceiver(receiver, filter, PERMISSION, null, Context.RECEIVER_EXPORTED);
            return true;
        } catch (Throwable tr) {
            Log.w(TAG, "Deferred receiver registration: " + tr.getClass().getSimpleName());
            return false;
        }
    }

    private static void executeCheck(Context ctx, ResultReceiver cb, long timeoutMs) {
        final String uniqueId = generateUniqueId();
        final String noncePlain = "testing-" + uniqueId;
        final byte[] nonceBytes = noncePlain.getBytes(StandardCharsets.UTF_8);
        final String testId = Base64.encodeToString(
                nonceBytes, Base64.URL_SAFE | Base64.NO_WRAP);

        // Step 1: Request Play Integrity token from Vending's local IntegrityService.
        TokenResult tokenResult = requestIntegrityToken(ctx, nonceBytes, timeoutMs);
        if (tokenResult.token == null) {
            sendError(cb, tokenResult.errorKind, tokenResult.errorCode, tokenResult.errorMessage);
            return;
        }

        // Step 2: Decode token via Play Store's FDFE /fdfe/decodeintegritytoken endpoint.
        final String fp = nonNull(Build.FINGERPRINT);
        final String brand = nonNull(Build.BRAND);
        final String device = nonNull(Build.DEVICE);
        final String model = nonNull(Build.MODEL);
        final byte[] reqBody = encodeDecodeRequest(
                tokenResult.token, fp, brand, device, model, uniqueId);

        AccountManager am = AccountManager.get(ctx);
        Account[] accounts = am.getAccountsByType("com.google");
        if (accounts == null || accounts.length == 0) {
            sendError(cb, ERR_NO_ACCOUNT, 0, "No Google account signed in on Play Store");
            return;
        }

        final String deviceIdHex = readGsfAndroidIdHex(ctx);
        final String userAgent = buildFinskyUserAgent(ctx);
        String lastErrKind = ERR_AUTH;
        int lastErrCode = 0;
        String lastErrMsg = "Could not obtain Google Play auth token";

        for (Account account : accounts) {
            String authToken = fetchAuthToken(am, account);
            if (TextUtils.isEmpty(authToken)) continue;

            HttpResult http = postDecode(reqBody, authToken, userAgent, deviceIdHex,
                    (int) Math.min(timeoutMs, 15_000L));
            if (http.status == 401) {
                try {
                    am.invalidateAuthToken(account.type, authToken);
                } catch (Throwable ignored) {
                }
                authToken = fetchAuthToken(am, account);
                if (!TextUtils.isEmpty(authToken)) {
                    http = postDecode(reqBody, authToken, userAgent, deviceIdHex,
                            (int) Math.min(timeoutMs, 15_000L));
                }
            }

            if (http.status == 200 && http.body != null) {
                String labelsRaw = parseDecodeResponse(http.body);
                if (labelsRaw == null) {
                    sendError(cb, ERR_PARSE, 200,
                            "Empty DecodeIntegrityTokenResponse from Play Store");
                    return;
                }
                ArrayList<String> labels = parseLabelsList(labelsRaw);
                final boolean meetsBasic = labels.contains("MEETS_BASIC_INTEGRITY");
                final boolean meetsDevice = labels.contains("MEETS_DEVICE_INTEGRITY")
                        || labels.contains("MEETS_STRONG_INTEGRITY");
                final boolean certHealed = meetsBasic && meetsDevice
                        && YasvaraSpoofEngine.healDeviceVerificationValuestore(ctx);
                final int certState = YasvaraSpoofEngine.readDeviceVerificationState(ctx);
                final String certLabel;
                if (certState == YasvaraSpoofEngine.DEVICE_CERT_CERTIFIED) {
                    certLabel = CERT_CERTIFIED;
                } else if (certState == YasvaraSpoofEngine.DEVICE_CERT_UNCERTIFIED) {
                    certLabel = CERT_UNCERTIFIED;
                } else {
                    certLabel = CERT_UNAVAILABLE;
                }

                Bundle out = new Bundle();
                out.putStringArrayList(EXTRA_LABELS, labels);
                out.putString(EXTRA_LABELS_RAW, labelsRaw);
                out.putString(EXTRA_FINGERPRINT, fp);
                out.putString(EXTRA_BRAND, brand);
                out.putString(EXTRA_DEVICE, device);
                out.putString(EXTRA_MODEL, model);
                out.putString(EXTRA_TEST_ID, testId);
                out.putLong(EXTRA_CHECKED_AT, System.currentTimeMillis());
                out.putString(EXTRA_PLAY_PROTECT_CERT, certLabel);
                out.putBoolean(EXTRA_PLAY_PROTECT_CERT_HEALED, certHealed);
                cb.send(RESULT_OK, out);
                if (certHealed) {
                    scheduleBackgroundReloadIfIdle();
                }
                return;
            }

            lastErrKind = http.errorKind != null ? http.errorKind : ERR_HTTP;
            lastErrCode = http.status;
            lastErrMsg = http.errorMessage != null ? http.errorMessage : ("HTTP " + http.status);
            if (http.status != 401 && http.status != 403) {
                break;
            }
        }

        sendError(cb, lastErrKind, lastErrCode, lastErrMsg);
    }

    private static void scheduleBackgroundReloadIfIdle() {
        Thread t = new Thread(() -> {
            try {
                // Allow PlayIntegrityClient to consume the ResultReceiver and unbind cleanly.
                Thread.sleep(750L);
                ActivityManager.RunningAppProcessInfo info =
                        new ActivityManager.RunningAppProcessInfo();
                ActivityManager.getMyMemoryState(info);
                if (info.importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED) {
                    Log.i(TAG, "Recycling cached Play Store process so healed certification loads");
                    Process.killProcess(Process.myPid());
                }
            } catch (Throwable ignored) {
            }
        }, "yasvara-pi-cert-reload");
        t.setDaemon(true);
        t.start();
    }

    private static TokenResult requestIntegrityToken(
            Context ctx, byte[] nonceBytes, long timeoutMs) {
        final CountDownLatch connectedLatch = new CountDownLatch(1);
        final CountDownLatch resultLatch = new CountDownLatch(1);
        final AtomicReference<IBinder> serviceRef = new AtomicReference<>();
        final AtomicReference<Bundle> responseRef = new AtomicReference<>();

        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                serviceRef.set(service);
                connectedLatch.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                serviceRef.set(null);
            }
        };

        boolean bound = false;
        try {
            Intent explicit = new Intent(INTEGRITY_SERVICE_ACTION)
                    .setComponent(new ComponentName(PKG_VENDING, INTEGRITY_SERVICE_CLASS));
            bound = ctx.bindService(explicit, conn, Context.BIND_AUTO_CREATE);
            if (!bound) {
                Intent implicit = new Intent(INTEGRITY_SERVICE_ACTION).setPackage(PKG_VENDING);
                bound = ctx.bindService(implicit, conn, Context.BIND_AUTO_CREATE);
            }
            if (!bound) {
                return TokenResult.err(ERR_BIND, -1, "Failed to bind Play Store IntegrityService");
            }
            if (!connectedLatch.await(Math.min(timeoutMs, 8_000L), TimeUnit.MILLISECONDS)) {
                return TokenResult.err(ERR_TIMEOUT, -1,
                        "Timed out connecting to Play Store IntegrityService");
            }
            IBinder binder = serviceRef.get();
            if (binder == null) {
                return TokenResult.err(ERR_BIND, -1, "IntegrityService binder unavailable");
            }

            Binder callback = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == TRANSACTION_ON_RESULT) {
                        data.enforceInterface(DESCRIPTOR_CALLBACK);
                        Bundle b = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : null;
                        responseRef.set(b);
                        resultLatch.countDown();
                        return true;
                    }
                    return false;
                }
            };

            Bundle req = new Bundle();
            req.putString("package.name", PKG_VENDING);
            req.putByteArray("nonce", nonceBytes);

            Parcel parcel = Parcel.obtain();
            try {
                parcel.writeInterfaceToken(DESCRIPTOR_SERVICE);
                parcel.writeInt(1);
                req.writeToParcel(parcel, 0);
                parcel.writeStrongBinder(callback);
                boolean ok = binder.transact(
                        TRANSACTION_REQUEST_TOKEN, parcel, null, IBinder.FLAG_ONEWAY);
                if (!ok) {
                    return TokenResult.err(ERR_BIND, -1,
                            "IIntegrityService.requestIntegrityToken transact failed");
                }
            } finally {
                parcel.recycle();
            }

            if (!resultLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return TokenResult.err(ERR_TIMEOUT, -1,
                        "Timed out waiting for Play Integrity token");
            }
            Bundle resp = responseRef.get();
            if (resp == null) {
                return TokenResult.err(ERR_INTEGRITY_API, -100,
                        "Null response from Play Store IntegrityService");
            }
            int err = resp.getInt("error", 0);
            if (err != 0) {
                return TokenResult.err(ERR_INTEGRITY_API, err, integrityErrorName(err));
            }
            String token = resp.getString("token");
            if (TextUtils.isEmpty(token)) {
                return TokenResult.err(ERR_INTEGRITY_API, -100,
                        "Empty token returned by Play Store IntegrityService");
            }
            return TokenResult.ok(token);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return TokenResult.err(ERR_TIMEOUT, -1, "Interrupted");
        } catch (Throwable tr) {
            return TokenResult.err(ERR_INTEGRITY_API, -100,
                    tr.getMessage() != null ? tr.getMessage() : tr.getClass().getSimpleName());
        } finally {
            if (bound) {
                try {
                    ctx.unbindService(conn);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String fetchAuthToken(AccountManager am, Account account) {
        try {
            Bundle b = am.getAuthToken(account, OAUTH_SCOPE, null, false, null, null)
                    .getResult(10L, TimeUnit.SECONDS);
            return b != null ? b.getString(AccountManager.KEY_AUTHTOKEN) : null;
        } catch (Throwable tr) {
            Log.w(TAG, "getAuthToken failed: " + tr.getClass().getSimpleName());
            return null;
        }
    }

    private static HttpResult postDecode(
            byte[] body, String authToken, String userAgent, String deviceIdHex, int timeoutMs) {
        HttpsURLConnection conn = null;
        try {
            conn = (HttpsURLConnection) new URL(FDFE_DECODE_URL).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Authorization", "Bearer " + authToken);
            conn.setRequestProperty("Content-Type", "application/x-protobuf");
            conn.setRequestProperty("User-Agent", userAgent);
            conn.setRequestProperty("Accept-Language", Locale.getDefault().toLanguageTag());
            if (!TextUtils.isEmpty(deviceIdHex)) {
                conn.setRequestProperty("X-DFE-Device-Id", deviceIdHex);
            }
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }
            int code = conn.getResponseCode();
            InputStream raw = code >= 200 && code < 400
                    ? conn.getInputStream() : conn.getErrorStream();
            byte[] respBytes = null;
            if (raw != null) {
                InputStream is = "gzip".equalsIgnoreCase(conn.getContentEncoding())
                        ? new GZIPInputStream(raw) : raw;
                try (InputStream in = is) {
                    respBytes = readAll(in, 256 * 1024);
                }
            }
            return new HttpResult(code, respBytes, code == 200 ? null : ERR_HTTP,
                    code == 200 ? null : ("FDFE HTTP " + code));
        } catch (java.net.SocketTimeoutException ste) {
            return new HttpResult(0, null, ERR_TIMEOUT, "Timed out decoding integrity token");
        } catch (IOException ioe) {
            return new HttpResult(0, null, ERR_NETWORK,
                    ioe.getMessage() != null ? ioe.getMessage() : ioe.getClass().getSimpleName());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > maxBytes) throw new IOException("Response too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String readGsfAndroidIdHex(Context ctx) {
        try (Cursor c = ctx.getContentResolver().query(
                GSERVICES_URI, null, null, new String[]{"android_id"}, null)) {
            if (c != null && c.moveToFirst() && c.getColumnCount() >= 2) {
                String raw = c.getString(1);
                if (!TextUtils.isEmpty(raw)) {
                    return Long.toHexString(Long.parseLong(raw.trim()));
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String buildFinskyUserAgent(Context ctx) {
        String versionName = "54.1.11-34";
        long versionCode = 85411140L;
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(PKG_VENDING, 0);
            if (!TextUtils.isEmpty(pi.versionName)) {
                versionName = pi.versionName.split(" ")[0];
            }
            versionCode = pi.getLongVersionCode();
        } catch (Throwable ignored) {
        }
        String abis = Build.SUPPORTED_ABIS != null ? TextUtils.join(";", Build.SUPPORTED_ABIS) : "";
        return String.format(Locale.US,
                "Android-Finsky/%s (api=3,versionCode=%d,sdk=%d,device=%s,hardware=%s,product=%s,"
                        + "platformVersionRelease=%s,model=%s,buildId=%s,isWideScreen=0,supportedAbis=%s)",
                sanitizeUa(versionName), versionCode, Build.VERSION.SDK_INT,
                sanitizeUa(Build.DEVICE), sanitizeUa(Build.HARDWARE), sanitizeUa(Build.PRODUCT),
                sanitizeUa(Build.VERSION.RELEASE), sanitizeUa(Build.MODEL),
                sanitizeUa(Build.ID), sanitizeUa(abis));
    }

    private static String sanitizeUa(String s) {
        if (s == null) return "";
        return s.replace(",", "").replace("(", "").replace(")", "").replace(" ", "%20");
    }

    private static String generateUniqueId() {
        SecureRandom rng = new SecureRandom();
        char[] chars = new char[TEST_ID_LEN];
        int n = TEST_ID_ALPHABET.length();
        for (int i = 0; i < TEST_ID_LEN; i++) {
            chars[i] = TEST_ID_ALPHABET.charAt(rng.nextInt(n));
        }
        return new String(chars);
    }

    private static void sendError(ResultReceiver cb, String kind, int code, String message) {
        Bundle b = new Bundle();
        b.putString(EXTRA_ERROR_KIND, kind != null ? kind : ERR_NETWORK);
        b.putInt(EXTRA_ERROR_CODE, code);
        b.putString(EXTRA_ERROR_MESSAGE, message != null ? message : "Unknown error");
        cb.send(RESULT_ERROR, b);
    }

    private static String nonNull(String s) {
        return s != null ? s : "";
    }

    private static String integrityErrorName(int code) {
        switch (code) {
            case -1: return "API_NOT_AVAILABLE (-1)";
            case -2: return "PLAY_STORE_NOT_FOUND (-2)";
            case -3: return "NETWORK_ERROR (-3)";
            case -4: return "PLAY_STORE_ACCOUNT_NOT_FOUND (-4)";
            case -5: return "APP_NOT_INSTALLED (-5)";
            case -6: return "PLAY_SERVICES_NOT_FOUND (-6)";
            case -7: return "APP_UID_MISMATCH (-7)";
            case -8: return "TOO_MANY_REQUESTS (-8)";
            case -9: return "CANNOT_BIND_TO_SERVICE (-9)";
            case -10: return "NONCE_TOO_SHORT (-10)";
            case -11: return "NONCE_TOO_LONG (-11)";
            case -12: return "GOOGLE_SERVER_UNAVAILABLE (-12)";
            case -13: return "NONCE_IS_NOT_BASE64 (-13)";
            case -14: return "PLAY_STORE_VERSION_OUTDATED (-14)";
            case -15: return "PLAY_SERVICES_VERSION_OUTDATED (-15)";
            case -16: return "CLOUD_PROJECT_NUMBER_IS_INVALID (-16)";
            case -17: return "CLIENT_TRANSIENT_ERROR (-17)";
            default: return "INTEGRITY_ERROR (" + code + ")";
        }
    }

    // ---- Protobuf wire codec (FDFE DecodeIntegrityTokenRequest / ResponseWrapper) ----

    private static byte[] encodeDecodeRequest(
            String token, String fp, String brand, String device, String model, String uniqueId) {
        // byan: DeviceMetadata { 1:fp, 2:brand, 3:device, 4:model, 5:uniqueId }
        ByteArrayOutputStream meta = new ByteArrayOutputStream();
        writeStringField(meta, 1, fp);
        writeStringField(meta, 2, brand);
        writeStringField(meta, 3, device);
        writeStringField(meta, 4, model);
        writeStringField(meta, 5, uniqueId);

        // byae: DeveloperSettingsRequest { 1:byan }
        ByteArrayOutputStream devReq = new ByteArrayOutputStream();
        writeBytesField(devReq, 1, meta.toByteArray());

        // byaf: DecodeIntegrityTokenRequest { 1:token, 2:byae }
        ByteArrayOutputStream req = new ByteArrayOutputStream();
        writeStringField(req, 1, token);
        writeBytesField(req, 2, devReq.toByteArray());
        return req.toByteArray();
    }

    /**
     * Parses {@code ResponseWrapper(1:Payload) -> Payload(223:DecodeIntegrityTokenResponse)
     * -> DecodeIntegrityTokenResponse(1:DeveloperSettingsResponse)
     * -> DeveloperSettingsResponse(1:labels)}.
     */
    static String parseDecodeResponse(byte[] responseWrapper) {
        byte[] payload = findLengthDelimitedField(responseWrapper, 0, responseWrapper.length, 1);
        if (payload == null) return null;
        byte[] decodeResp = findLengthDelimitedField(payload, 0, payload.length, 223);
        if (decodeResp == null) return null;
        byte[] devResp = findLengthDelimitedField(decodeResp, 0, decodeResp.length, 1);
        if (devResp == null) return null;
        byte[] labelsBytes = findLengthDelimitedField(devResp, 0, devResp.length, 1);
        if (labelsBytes == null) return "[]";
        return new String(labelsBytes, StandardCharsets.UTF_8);
    }

    static ArrayList<String> parseLabelsList(String raw) {
        ArrayList<String> out = new ArrayList<>();
        if (raw == null) return out;
        String trimmed = raw.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty()) return out;
        for (String part : trimmed.split(",")) {
            String item = part.trim();
            if (!item.isEmpty()) out.add(item);
        }
        return out;
    }

    private static void writeStringField(ByteArrayOutputStream out, int fieldNum, String val) {
        if (val == null || val.isEmpty()) return;
        writeBytesField(out, fieldNum, val.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesField(ByteArrayOutputStream out, int fieldNum, byte[] data) {
        writeVarint(out, ((long) fieldNum << 3) | 2L);
        writeVarint(out, data.length);
        out.write(data, 0, data.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long v) {
        long val = v;
        while ((val & ~0x7FL) != 0L) {
            out.write((int) ((val & 0x7FL) | 0x80L));
            val >>>= 7;
        }
        out.write((int) val);
    }

    private static byte[] findLengthDelimitedField(
            byte[] buf, int start, int end, int targetField) {
        int[] pos = new int[]{start};
        while (pos[0] < end) {
            long tag = readVarint(buf, pos, end);
            if (tag <= 0) return null;
            int fieldNum = (int) (tag >>> 3);
            int wireType = (int) (tag & 7L);
            switch (wireType) {
                case 0: // varint
                    readVarint(buf, pos, end);
                    break;
                case 1: // 64-bit
                    pos[0] += 8;
                    if (pos[0] > end) return null;
                    break;
                case 2: // length-delimited
                    long lenL = readVarint(buf, pos, end);
                    if (lenL < 0 || lenL > end - pos[0]) return null;
                    int len = (int) lenL;
                    if (fieldNum == targetField) {
                        byte[] slice = new byte[len];
                        System.arraycopy(buf, pos[0], slice, 0, len);
                        return slice;
                    }
                    pos[0] += len;
                    break;
                case 3: // start group
                    if (!skipGroup(buf, pos, end, fieldNum)) return null;
                    break;
                case 4: // unexpected end group
                    return null;
                case 5: // 32-bit
                    pos[0] += 4;
                    if (pos[0] > end) return null;
                    break;
                default:
                    return null;
            }
        }
        return null;
    }

    private static boolean skipGroup(byte[] buf, int[] pos, int end, int groupField) {
        while (pos[0] < end) {
            long tag = readVarint(buf, pos, end);
            if (tag <= 0) return false;
            int fieldNum = (int) (tag >>> 3);
            int wireType = (int) (tag & 7L);
            if (wireType == 4) {
                return fieldNum == groupField;
            }
            switch (wireType) {
                case 0:
                    readVarint(buf, pos, end);
                    break;
                case 1:
                    pos[0] += 8;
                    break;
                case 2:
                    long len = readVarint(buf, pos, end);
                    if (len < 0 || len > end - pos[0]) return false;
                    pos[0] += (int) len;
                    break;
                case 3:
                    if (!skipGroup(buf, pos, end, fieldNum)) return false;
                    break;
                case 5:
                    pos[0] += 4;
                    break;
                default:
                    return false;
            }
        }
        return false;
    }

    private static long readVarint(byte[] buf, int[] pos, int end) {
        long res = 0L;
        int shift = 0;
        while (pos[0] < end && shift < 64) {
            int b = buf[pos[0]++] & 0xFF;
            res |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return res;
            shift += 7;
        }
        return -1L;
    }

    private static final class TokenResult {
        final String token;
        final String errorKind;
        final int errorCode;
        final String errorMessage;

        private TokenResult(String token, String errorKind, int errorCode, String errorMessage) {
            this.token = token;
            this.errorKind = errorKind;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
        }

        static TokenResult ok(String token) {
            return new TokenResult(token, null, 0, null);
        }

        static TokenResult err(String kind, int code, String msg) {
            return new TokenResult(null, kind, code, msg);
        }
    }

    private static final class HttpResult {
        final int status;
        final byte[] body;
        final String errorKind;
        final String errorMessage;

        HttpResult(int status, byte[] body, String errorKind, String errorMessage) {
            this.status = status;
            this.body = body;
            this.errorKind = errorKind;
            this.errorMessage = errorMessage;
        }
    }
}
