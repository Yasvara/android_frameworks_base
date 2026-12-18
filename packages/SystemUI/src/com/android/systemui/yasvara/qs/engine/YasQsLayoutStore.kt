/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.engine

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.android.systemui.yasvara.theme.YasThemeKeys
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONException
import org.json.JSONObject

/**
 * In-memory reactive store and background `Settings.Secure` persistence bridge for per-skin
 * Quick Settings layouts stored under `yasvara_theme` (`qs.layouts.<style>`).
 */
object YasQsLayoutStore {

    private const val TAG = "YasQsLayoutStore"
    private const val KEY_QS = "qs"
    private const val KEY_LAYOUTS = "layouts"

    private val _layouts = MutableStateFlow<Map<String, QsSkinLayout>>(emptyMap())

    /** Live map of normalized skin style id -> [QsSkinLayout]. */
    val layouts: StateFlow<Map<String, QsSkinLayout>> = _layouts.asStateFlow()

    /** Single-threaded executor serializing read-modify-write persistence to `yasvara_theme`. */
    private val persistExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "YasQsLayoutStore-IO").apply { isDaemon = true }
    }

    /**
     * Returns the current [QsSkinLayout] for [style], falling back to
     * [QsLayoutSchema.defaultFor] when no custom layout is loaded for that skin.
     */
    fun getLayout(style: String, fallbackSpecs: List<String> = emptyList()): QsSkinLayout {
        val key = normalizeStyle(style)
        return _layouts.value[key] ?: QsLayoutSchema.defaultFor(key, fallbackSpecs)
    }

    /**
     * Updates the in-memory [layouts] flow immediately for zero-lag UI rendering and
     * asynchronously persists [layout] into `Settings.Secure` (`yasvara_theme`) under
     * `qs.layouts.<style>` without clobbering any sibling theme keys.
     */
    fun updateLayout(context: Context, layout: QsSkinLayout) {
        val key = normalizeStyle(layout.style)
        val normalizedLayout = if (layout.style == key) layout else layout.copy(style = key)
        _layouts.update { current -> current + (key to normalizedLayout) }

        val appContext = context.applicationContext ?: context
        persistExecutor.execute {
            persistLayoutLocked(appContext, key, normalizedLayout)
        }
    }

    /**
     * Synchronizes the in-memory layout store from the `qs` JSON section of `yasvara_theme`.
     * Called by `YasThemeRepository` whenever `yasvara_theme` updates externally (e.g. from Laras).
     */
    fun syncFromThemeJson(qsJson: JSONObject?) {
        val layoutsObj = qsJson?.optJSONObject(KEY_LAYOUTS)
        if (layoutsObj == null) {
            _layouts.value = emptyMap()
            return
        }

        val parsed = LinkedHashMap<String, QsSkinLayout>()
        val keys = layoutsObj.keys()
        while (keys.hasNext()) {
            val rawKey = keys.next()
            val normalizedKey = normalizeStyle(rawKey)
            if (normalizedKey.isEmpty()) continue
            if (layoutsObj.optJSONObject(rawKey) == null) continue
            parsed[normalizedKey] = QsLayoutSchema.fromJson(qsJson, normalizedKey)
        }
        _layouts.value = parsed
    }

    private fun persistLayoutLocked(
        context: Context,
        styleKey: String,
        layout: QsSkinLayout,
    ) {
        try {
            val resolver = context.contentResolver
            val raw = Settings.Secure.getString(resolver, YasThemeKeys.THEME)
            val root = if (!raw.isNullOrBlank()) {
                try {
                    JSONObject(raw)
                } catch (e: JSONException) {
                    Log.w(TAG, "Malformed yasvara_theme JSON; initializing container", e)
                    JSONObject()
                }
            } else {
                JSONObject()
            }

            val qsObj = root.optJSONObject(KEY_QS) ?: JSONObject()
            val layoutsObj = qsObj.optJSONObject(KEY_LAYOUTS) ?: JSONObject()
            layoutsObj.put(styleKey, QsLayoutSchema.toJson(layout))
            qsObj.put(KEY_LAYOUTS, layoutsObj)
            root.put(KEY_QS, qsObj)

            Settings.Secure.putString(resolver, YasThemeKeys.THEME, root.toString())
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to persist QS layout for style=$styleKey", t)
        }
    }

    private fun normalizeStyle(style: String): String =
        when (val s = style.trim().lowercase()) {
            "cos", "coloros" -> "coloros"
            "hyperos", "hyperos4" -> "hyperos4"
            else -> s
        }
}
