// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

package com.android.server;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.UriRelativeFilter;
import android.content.UriRelativeFilterGroup;
import android.net.Uri;
import android.os.PatternMatcher;
import android.util.ArrayMap;
import android.util.ArraySet;

import dalvik.annotation.optimization.CriticalNative;
import dalvik.annotation.optimization.FastNative;

import java.lang.ref.Cleaner;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Zero-GC bridge to the off-heap flat-arena Rust {@code IntentFilter} index & matcher
 * ({@code libyasvara_intent_resolver}).
 *
 * <p>Serializes all filters and bucket lists into a single flat wire buffer once per snapshot
 * rebuild, shares immutable native {@code Arc<ResolverSnapshot>} instances across
 * {@code ComponentResolverSnapshot} copies in O(1), and executes {@code queryIntent()} with
 * zero intermediate Java collection allocations.
 */
final class YasvaraIntentResolverIndex {
    private static final int WIRE_MAGIC = 0x59495231; // "YIR1"
    private static final int WIRE_VERSION = 1;
    private static final int INITIAL_RESULT_CAP = 256; // 128 (filterIdx, matchScore) pairs

    private static final Cleaner sCleaner = Cleaner.create();

    private static final ThreadLocal<int[]> sResultBuf =
            ThreadLocal.withInitial(() -> new int[INITIAL_RESULT_CAP]);

    private YasvaraIntentResolverIndex() {}

    /** Refcounted immutable handle to a Rust {@code Arc<ResolverSnapshot>}. */
    static final class SnapshotHandle {
        final long nativePtr;
        @SuppressWarnings("unused")
        private final Cleaner.Cleanable mCleanable;

        SnapshotHandle(long ptr) {
            this.nativePtr = ptr;
            this.mCleanable = sCleaner.register(this, new Releaser(ptr));
        }

        /** O(1) Rust {@code Arc::clone} for zero-copy {@code ComponentResolverSnapshot} sharing. */
        @Nullable
        SnapshotHandle cloneHandle() {
            final long cloned = nativeCloneSnapshot(nativePtr);
            return cloned != 0L ? new SnapshotHandle(cloned) : null;
        }

        private static final class Releaser implements Runnable {
            private final long mPtr;

            Releaser(long ptr) {
                mPtr = ptr;
            }

            @Override
            public void run() {
                if (mPtr != 0L) {
                    nativeReleaseSnapshot(mPtr);
                }
            }
        }
    }

    /** Fast growable little-endian binary writer for single-JNI-call snapshot construction. */
    private static final class WireWriter {
        byte[] buf;
        int pos;

        WireWriter(int initialCap) {
            buf = new byte[initialCap];
        }

        private void ensure(int extra) {
            final int need = pos + extra;
            if (need > buf.length) {
                int newCap = buf.length << 1;
                while (newCap < need) {
                    newCap <<= 1;
                }
                buf = Arrays.copyOf(buf, newCap);
            }
        }

        void writeU8(int v) {
            ensure(1);
            buf[pos++] = (byte) v;
        }

        void writeU16(int v) {
            ensure(2);
            buf[pos++] = (byte) (v & 0xFF);
            buf[pos++] = (byte) ((v >>> 8) & 0xFF);
        }

        void writeU32(int v) {
            ensure(4);
            buf[pos++] = (byte) (v & 0xFF);
            buf[pos++] = (byte) ((v >>> 8) & 0xFF);
            buf[pos++] = (byte) ((v >>> 16) & 0xFF);
            buf[pos++] = (byte) ((v >>> 24) & 0xFF);
        }

        boolean writeString(@Nullable String s) {
            if (s == null || s.isEmpty()) {
                writeU16(0);
                return true;
            }
            final int charLen = s.length();
            // Fast zero-alloc ASCII path (99.99% of Android filter strings)
            boolean allAscii = true;
            for (int i = 0; i < charLen; i++) {
                if (s.charAt(i) >= 0x80) {
                    allAscii = false;
                    break;
                }
            }
            if (allAscii) {
                if (charLen > 0xFFFF) {
                    return false;
                }
                ensure(2 + charLen);
                buf[pos++] = (byte) (charLen & 0xFF);
                buf[pos++] = (byte) ((charLen >>> 8) & 0xFF);
                for (int i = 0; i < charLen; i++) {
                    buf[pos++] = (byte) s.charAt(i);
                }
                return true;
            }
            final byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > 0xFFFF) {
                return false;
            }
            ensure(2 + utf8.length);
            buf[pos++] = (byte) (utf8.length & 0xFF);
            buf[pos++] = (byte) ((utf8.length >>> 8) & 0xFF);
            System.arraycopy(utf8, 0, buf, pos, utf8.length);
            pos += utf8.length;
            return true;
        }
    }

    private static <F> boolean writeBucketMap(
            WireWriter w,
            ArrayMap<String, F[]> map,
            IdentityHashMap<F, Integer> filterToIdx) {
        final int mapSize = map.size();
        w.writeU32(mapSize);
        for (int i = 0; i < mapSize; i++) {
            if (!w.writeString(map.keyAt(i))) {
                return false;
            }
            final F[] arr = map.valueAt(i);
            int count = 0;
            if (arr != null) {
                while (count < arr.length && arr[count] != null) {
                    count++;
                }
            }
            // Write exact valid count (skipping any stale entry not in filterToIdx)
            final int countPos = w.pos;
            w.writeU32(0);
            int written = 0;
            if (arr != null) {
                for (int j = 0; j < count; j++) {
                    final Integer idx = filterToIdx.get(arr[j]);
                    if (idx != null) {
                        w.writeU32(idx);
                        written++;
                    }
                }
            }
            w.buf[countPos] = (byte) (written & 0xFF);
            w.buf[countPos + 1] = (byte) ((written >>> 8) & 0xFF);
            w.buf[countPos + 2] = (byte) ((written >>> 16) & 0xFF);
            w.buf[countPos + 3] = (byte) ((written >>> 24) & 0xFF);
        }
        return true;
    }

    /**
     * Serializes {@code filters} and all 6 exact insertion-ordered bucket maps into an
     * immutable off-heap {@link SnapshotHandle} in a single JNI call.
     */
    @Nullable
    static <F> SnapshotHandle buildSnapshot(
            @NonNull IntentResolver<F, ?> resolver,
            @NonNull F[] filters,
            @NonNull ArrayMap<String, F[]> typeToFilter,
            @NonNull ArrayMap<String, F[]> baseTypeToFilter,
            @NonNull ArrayMap<String, F[]> wildTypeToFilter,
            @NonNull ArrayMap<String, F[]> schemeToFilter,
            @NonNull ArrayMap<String, F[]> actionToFilter,
            @NonNull ArrayMap<String, F[]> typedActionToFilter) {
        final int n = filters.length;
        final IdentityHashMap<F, Integer> filterToIdx = new IdentityHashMap<>(n * 2);
        final WireWriter w = new WireWriter(Math.max(4096, n * 96));

        w.writeU32(WIRE_MAGIC);
        w.writeU16(WIRE_VERSION);
        w.writeU8(1); // explicit bucket lists preserving exact insertion order
        w.writeU8(0);
        w.writeU32(n);

        for (int i = 0; i < n; i++) {
            final F f = filters[i];
            filterToIdx.put(f, i);
            final IntentFilter inf = resolver.getIntentFilter(f);
            if (inf == null) {
                return null;
            }

            final boolean hasNonEmptyExtras = !inf.getExtras().isEmpty();
            w.writeU8(hasNonEmptyExtras ? 1 : 0);

            // Actions
            final int nActions = inf.countActions();
            if (nActions > 0xFFFF) return null;
            w.writeU16(nActions);
            for (int j = 0; j < nActions; j++) {
                if (!w.writeString(inf.getAction(j))) return null;
            }

            // Categories
            final int nCats = inf.countCategories();
            if (nCats > 0xFFFF) return null;
            w.writeU16(nCats);
            for (int j = 0; j < nCats; j++) {
                if (!w.writeString(inf.getCategory(j))) return null;
            }

            // Schemes
            final int nSchemes = inf.countDataSchemes();
            if (nSchemes > 0xFFFF) return null;
            w.writeU16(nSchemes);
            for (int j = 0; j < nSchemes; j++) {
                if (!w.writeString(inf.getDataScheme(j))) return null;
            }

            // Data types (static + dynamic union in internal Android format)
            final int nTypes = inf.countDataTypes();
            if (nTypes > 0xFFFF) return null;
            w.writeU16(nTypes);
            for (int j = 0; j < nTypes; j++) {
                if (!w.writeString(inf.getDataType(j))) return null;
            }

            // Scheme-specific parts
            final int nSsps = inf.countDataSchemeSpecificParts();
            if (nSsps > 0xFFFF) return null;
            w.writeU16(nSsps);
            for (int j = 0; j < nSsps; j++) {
                final PatternMatcher pm = inf.getDataSchemeSpecificPart(j);
                w.writeU8(pm.getType());
                if (!w.writeString(pm.getPath())) return null;
            }

            // Authorities
            final int nAuths = inf.countDataAuthorities();
            if (nAuths > 0xFFFF) return null;
            w.writeU16(nAuths);
            for (int j = 0; j < nAuths; j++) {
                final IntentFilter.AuthorityEntry ae = inf.getDataAuthority(j);
                w.writeU32(ae.getPort());
                if (!w.writeString(ae.getHost())) return null;
            }

            // Paths
            final int nPaths = inf.countDataPaths();
            if (nPaths > 0xFFFF) return null;
            w.writeU16(nPaths);
            for (int j = 0; j < nPaths; j++) {
                final PatternMatcher pm = inf.getDataPath(j);
                w.writeU8(pm.getType());
                if (!w.writeString(pm.getPath())) return null;
            }

            // UriRelativeFilterGroups (Android 15+/17)
            final int nGroups = inf.countUriRelativeFilterGroups();
            if (nGroups > 0xFFFF) return null;
            w.writeU16(nGroups);
            for (int j = 0; j < nGroups; j++) {
                final UriRelativeFilterGroup group = inf.getUriRelativeFilterGroup(j);
                w.writeU8(group.getAction());
                final Collection<UriRelativeFilter> rfs = group.getUriRelativeFilters();
                final int nRfs = rfs.size();
                if (nRfs > 0xFFFF) return null;
                w.writeU16(nRfs);
                for (UriRelativeFilter rf : rfs) {
                    w.writeU8(rf.getUriPart());
                    w.writeU8(rf.getPatternType());
                    if (!w.writeString(rf.getFilter())) return null;
                }
            }
        }

        // Exact 6 bucket tables
        if (!writeBucketMap(w, typeToFilter, filterToIdx)) return null;
        if (!writeBucketMap(w, baseTypeToFilter, filterToIdx)) return null;
        if (!writeBucketMap(w, wildTypeToFilter, filterToIdx)) return null;
        if (!writeBucketMap(w, schemeToFilter, filterToIdx)) return null;
        if (!writeBucketMap(w, actionToFilter, filterToIdx)) return null;
        if (!writeBucketMap(w, typedActionToFilter, filterToIdx)) return null;

        final long ptr = nativeBuildSnapshot(w.buf, w.pos);
        return ptr != 0L ? new SnapshotHandle(ptr) : null;
    }

    static int[] acquireResultBuf() {
        return sResultBuf.get();
    }

    static int[] growResultBuf(int minInts) {
        int cap = INITIAL_RESULT_CAP;
        while (cap < minInts) {
            cap <<= 1;
        }
        final int[] grown = new int[cap];
        sResultBuf.set(grown);
        return grown;
    }

    /**
     * Zero-allocation intent query against {@code handle}.
     * Writes packed {@code [filterIdx0, matchScore0, ...]} into {@code outPairs} and returns
     * total ints needed ({@code 2 * matchCount}), or {@code -1} on error.
     */
    static int query(
            @NonNull SnapshotHandle handle,
            @NonNull Intent intent,
            @Nullable String resolvedType,
            boolean defaultOnly,
            @NonNull int[] outPairs) {
        final String action = intent.getAction();
        final String scheme = intent.getScheme();
        final Uri data = intent.getData();
        final boolean hasDataUri = data != null;
        final String host;
        final int port;
        final String path;
        final String ssp;
        final String query;
        final String fragment;
        if (hasDataUri) {
            host = data.getHost();
            port = data.getPort();
            path = data.getPath();
            ssp = data.getSchemeSpecificPart();
            query = data.getQuery();
            fragment = data.getFragment();
        } else {
            host = null;
            port = -1;
            path = null;
            ssp = null;
            query = null;
            fragment = null;
        }

        // Zero-allocation category extraction for 0, 1, or 2 categories (no FastImmutableArraySet!).
        String cat0 = null;
        String cat1 = null;
        String[] extraCats = null;
        final Set<String> categories = intent.getCategories();
        if (categories != null && !categories.isEmpty()) {
            final int size = categories.size();
            if (categories instanceof ArraySet) {
                final ArraySet<String> set = (ArraySet<String>) categories;
                if (size == 1) {
                    cat0 = set.valueAt(0);
                } else if (size == 2) {
                    cat0 = set.valueAt(0);
                    cat1 = set.valueAt(1);
                } else {
                    extraCats = new String[size];
                    for (int i = 0; i < size; i++) {
                        extraCats[i] = set.valueAt(i);
                    }
                }
            } else if (size == 1) {
                cat0 = categories.iterator().next();
            } else if (size == 2) {
                final java.util.Iterator<String> it = categories.iterator();
                cat0 = it.next();
                cat1 = it.next();
            } else {
                extraCats = categories.toArray(new String[size]);
            }
        }

        return nativeQuery(
                handle.nativePtr,
                action,
                resolvedType,
                scheme,
                hasDataUri,
                host,
                port,
                path,
                ssp,
                query,
                fragment,
                cat0,
                cat1,
                extraCats,
                defaultOnly,
                outPairs);
    }

    private static native long nativeBuildSnapshot(byte[] wire, int wireLen);
    @CriticalNative
    private static native long nativeCloneSnapshot(long handle);
    @CriticalNative
    private static native void nativeReleaseSnapshot(long handle);
    @FastNative
    private static native int nativeQuery(
            long handle,
            @Nullable String action,
            @Nullable String resolvedType,
            @Nullable String scheme,
            boolean hasDataUri,
            @Nullable String host,
            int port,
            @Nullable String path,
            @Nullable String ssp,
            @Nullable String query,
            @Nullable String fragment,
            @Nullable String cat0,
            @Nullable String cat1,
            @Nullable String[] extraCats,
            boolean defaultOnly,
            int[] outPairs);
}
