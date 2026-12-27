/*
 * Copyright (C) 2014 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.server.notification;

import android.util.Slog;

import java.util.Comparator;

/**
 * Sorts notifications by their global sort key.
 */
public class GlobalSortKeyComparator implements Comparator<NotificationRecord> {
    private final static String TAG = "GlobalSortComp";

    @Override
    public int compare(NotificationRecord left, NotificationRecord right) {
        if (!left.hasGlobalSortKey()) {
            Slog.wtf(TAG, "Missing left global sort key: " + left);
            return 1;
        }
        if (!right.hasGlobalSortKey()) {
            Slog.wtf(TAG, "Missing right global sort key: " + right);
            return -1;
        }
        if (left.hasPackedGlobalSortKey() && right.hasPackedGlobalSortKey()) {
            int cmp = Integer.compare(
                    left.getSortCriticality(), right.getSortCriticality());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(
                    left.getSortGroupProxyRank(), right.getSortGroupProxyRank());
            if (cmp != 0) {
                return cmp;
            }
            // '0' (summary) < '1' (non-summary)
            final boolean lSum = left.isSortGroupSummary();
            final boolean rSum = right.isSortGroupSummary();
            if (lSum != rSum) {
                return lSum ? -1 : 1;
            }
            // gsk="" (0, "esk") < non-null non-empty (1, "gsk=...") < null (2, "nsk")
            final String lGsk = left.getSortGroupSortKey();
            final String rGsk = right.getSortGroupSortKey();
            final int lCat = (lGsk == null) ? 2 : (lGsk.isEmpty() ? 0 : 1);
            final int rCat = (rGsk == null) ? 2 : (rGsk.isEmpty() ? 0 : 1);
            if (lCat != rCat) {
                return lCat - rCat;
            }
            if (lCat == 1) {
                final int lLen = lGsk.length();
                final int rLen = rGsk.length();
                final int minLen = Math.min(lLen, rLen);
                for (int i = 0; i < minLen; i++) {
                    final char lc = lGsk.charAt(i);
                    final char rc = rGsk.charAt(i);
                    if (lc != rc) {
                        return lc - rc;
                    }
                }
                if (lLen != rLen) {
                    // Exact UTF-16 tie-break when one non-empty gsk is a prefix of the other
                    // (the ":rnk=0x..." suffix character ':' can sort above or below next char).
                    return left.getGlobalSortKey().compareTo(right.getGlobalSortKey());
                }
            }
            return Integer.compare(
                    left.getSortAuthoritativeRank(), right.getSortAuthoritativeRank());
        }
        return left.getGlobalSortKey().compareTo(right.getGlobalSortKey());
    }
}
