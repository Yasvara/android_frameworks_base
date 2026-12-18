/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.engine

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max

/** Block categories supported in customizable Quick Settings skin layouts. */
enum class QsBlockType {
    TILE,
    HERO,
    MEDIA,
    BRIGHTNESS,
    VOLUME,
    RINGER,
}

/** Scrolling and pagination strategy used by a Quick Settings skin layout. */
enum class QsScrollMode {
    TWO_ZONE_PAGER,
    VERTICAL_SPRING,
}

/** A single positioned block inside a skin's Quick Settings grid. */
@Immutable
data class QsLayoutItem(
    val id: String,
    val type: QsBlockType,
    val spec: String,
    val page: Int = 0,
    val row: Int = 0,
    val col: Int = 0,
    val colSpan: Int = 1,
    val rowSpan: Int = 1,
)

/** Complete grid layout definition for a specific Quick Settings skin style. */
@Immutable
data class QsSkinLayout(
    val style: String,
    val scrollMode: QsScrollMode,
    val columns: Int = 4,
    val items: List<QsLayoutItem>,
)

/**
 * Schema, JSON serialization, default builders, and 4-stage collision-resolving grid reflow
 * algorithms for customizable Quick Settings layouts.
 */
object QsLayoutSchema {

    private const val DEFAULT_COLUMNS = 4
    private const val MIN_COLUMNS = 2
    private const val MAX_COLUMNS = 8

    private const val COLOROS_STYLE = "coloros"
    private const val HYPEROS4_STYLE = "hyperos4"
    private const val COLOROS_ZONE_B_ROWS_PER_PAGE = 3
    private const val COLOROS_ZONE_B_TILES_PER_PAGE = 12

    private val VALID_SPANS: List<Pair<Int, Int>> = listOf(
        1 to 1,
        2 to 1,
        1 to 2,
        2 to 2,
        4 to 1,
        4 to 2,
    )

    /** Builds the default [QsSkinLayout] for [style] populated with [tileSpecs]. */
    fun defaultFor(style: String, tileSpecs: List<String> = emptyList()): QsSkinLayout {
        val normalized = normalizeStyle(style)
        val cleanSpecs = tileSpecs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        return when (normalized) {
            COLOROS_STYLE -> buildColorOsDefault(cleanSpecs)
            else -> buildHyperOs4Default(normalized.ifEmpty { HYPEROS4_STYLE }, cleanSpecs)
        }
    }

    /**
     * Parses a [QsSkinLayout] for [style] from [json].
     *
     * Accepts either a `qs` container object holding `layouts.<style>` or a direct serialized
     * layout object. Falls back cleanly to [defaultFor] when absent or malformed.
     */
    fun fromJson(
        json: JSONObject?,
        style: String,
        fallbackSpecs: List<String> = emptyList(),
    ): QsSkinLayout {
        val normalized = normalizeStyle(style)
        if (json == null) return defaultFor(normalized, fallbackSpecs)

        val layoutObj = resolveLayoutObject(json, normalized)
            ?: return defaultFor(normalized, fallbackSpecs)

        val defaultScrollMode = defaultScrollModeFor(normalized)
        val scrollMode = parseScrollMode(layoutObj.optString("scrollMode"), defaultScrollMode)
        val columns = layoutObj.optInt("columns", DEFAULT_COLUMNS).coerceIn(MIN_COLUMNS, MAX_COLUMNS)
        val rawItems = layoutObj.optJSONArray("items")
            ?: return defaultFor(normalized, fallbackSpecs)

        val parsed = ArrayList<QsLayoutItem>(rawItems.length())
        val seenIds = HashSet<String>(rawItems.length())

        for (i in 0 until rawItems.length()) {
            val itemObj = rawItems.optJSONObject(i) ?: continue
            val id = itemObj.optString("id").trim()
            val spec = itemObj.optString("spec").trim()
            val type = parseBlockType(itemObj.optString("type")) ?: continue
            if (id.isEmpty() || spec.isEmpty() || !seenIds.add(id)) continue

            val colSpan = itemObj.optInt("colSpan", 1).coerceIn(1, columns)
            val rowSpan = itemObj.optInt("rowSpan", 1).coerceIn(1, 2)
            val page = if (scrollMode == QsScrollMode.VERTICAL_SPRING) {
                0
            } else {
                itemObj.optInt("page", 0).coerceAtLeast(0)
            }
            val row = itemObj.optInt("row", 0).coerceAtLeast(0)
            val col = itemObj.optInt("col", 0).coerceIn(0, (columns - colSpan).coerceAtLeast(0))

            parsed.add(
                QsLayoutItem(
                    id = id,
                    type = type,
                    spec = spec,
                    page = page,
                    row = row,
                    col = col,
                    colSpan = colSpan,
                    rowSpan = rowSpan,
                ),
            )
        }

        if (parsed.isEmpty()) {
            return defaultFor(normalized, fallbackSpecs)
        }

        val resolved = resolveAllOverlaps(
            items = parsed,
            columns = columns,
            scrollMode = scrollMode,
        )
        return QsSkinLayout(
            style = normalized.ifEmpty { HYPEROS4_STYLE },
            scrollMode = scrollMode,
            columns = columns,
            items = resolved,
        )
    }

    /** Serializes [layout] to a [JSONObject] suitable for `yasvara_theme` persistence. */
    fun toJson(layout: QsSkinLayout): JSONObject {
        val itemsArray = JSONArray()
        for (item in layout.items) {
            val itemObj = JSONObject().apply {
                put("id", item.id)
                put("type", item.type.name)
                put("spec", item.spec)
                put("page", item.page)
                put("row", item.row)
                put("col", item.col)
                put("colSpan", item.colSpan)
                put("rowSpan", item.rowSpan)
            }
            itemsArray.put(itemObj)
        }
        return JSONObject().apply {
            put("style", layout.style)
            put("scrollMode", layout.scrollMode.name)
            put("columns", layout.columns)
            put("items", itemsArray)
        }
    }

    /**
     * Moves [fromId] to ([targetPage], [targetRow], [targetCol]) using 4-stage collision
     * resolution and compaction:
     * 1. Direct placement or exact-footprint swap when colliding with a single equal-sized block.
     * 2. Horizontal shift on the colliding block's current row.
     * 3. Vertical push and cascade reflow for remaining displaced blocks.
     * 4. Compaction and Zone B page-overflow normalization while guaranteeing zero overlaps.
     */
    fun swapAndReflow(
        layout: QsSkinLayout,
        fromId: String,
        targetRow: Int,
        targetCol: Int,
        targetPage: Int = 0,
    ): QsSkinLayout {
        val moving = layout.items.firstOrNull { it.id == fromId } ?: return layout
        val cols = layout.columns.coerceIn(MIN_COLUMNS, MAX_COLUMNS)
        val effectivePage = if (layout.scrollMode == QsScrollMode.VERTICAL_SPRING) {
            0
        } else {
            targetPage.coerceAtLeast(0)
        }
        val clampedRow = targetRow.coerceAtLeast(0)
        val clampedCol = targetCol.coerceIn(0, (cols - moving.colSpan).coerceAtLeast(0))

        if (moving.page == effectivePage && moving.row == clampedRow && moving.col == clampedCol) {
            return layout
        }

        val placedMoving = moving.copy(
            page = effectivePage,
            row = clampedRow,
            col = clampedCol,
        )
        val others = layout.items.filter { it.id != fromId }
        val samePageOthers = others.filter { it.page == effectivePage }
        val otherPages = others.filter { it.page != effectivePage }

        // Stage 1: Direct placement or exact-size swap.
        val directCollisions = samePageOthers.filter { overlaps(placedMoving, it) }
        if (directCollisions.isEmpty()) {
            val combined = otherPages + samePageOthers + placedMoving
            val normalized = compactAndNormalize(combined, cols, layout.scrollMode, pinnedId = fromId)
            return layout.copy(columns = cols, items = normalized)
        }

        if (directCollisions.size == 1) {
            val victim = directCollisions.first()
            if (victim.colSpan == moving.colSpan && victim.rowSpan == moving.rowSpan) {
                val swappedVictim = victim.copy(
                    page = moving.page,
                    row = moving.row,
                    col = moving.col.coerceIn(0, (cols - victim.colSpan).coerceAtLeast(0)),
                )
                val targetPageItems = samePageOthers.filter { it.id != victim.id }
                val nonTargetItems = if (moving.page == effectivePage) {
                    otherPages
                } else {
                    otherPages
                }
                val canSwapCleanly = (nonTargetItems + targetPageItems)
                    .filter { it.page == swappedVictim.page }
                    .none { overlaps(swappedVictim, it) }
                if (canSwapCleanly) {
                    val combined = nonTargetItems + targetPageItems + placedMoving + swappedVictim
                    val normalized = compactAndNormalize(
                        combined,
                        cols,
                        layout.scrollMode,
                        pinnedId = fromId,
                    )
                    return layout.copy(columns = cols, items = normalized)
                }
            }
        }

        // Stages 2 & 3: Horizontal shift followed by vertical push & cascade reflow.
        val resolvedPage = reflowPageWithPinned(
            pinned = placedMoving,
            pageItems = samePageOthers,
            cols = cols,
        )

        // Stage 4: Compaction & Zone B overflow normalization.
        val combined = otherPages + resolvedPage
        val normalized = compactAndNormalize(combined, cols, layout.scrollMode, pinnedId = fromId)
        return layout.copy(columns = cols, items = normalized)
    }

    /**
     * Resizes [itemId] to ([newColSpan] x [newRowSpan]) snapped to the supported span set
     * (`1x1`, `2x1`, `1x2`, `2x2`, `4x1`, `4x2`), clamped to [QsSkinLayout.columns], and reflows
     * any displaced neighbors without overlaps.
     */
    fun resizeItem(
        layout: QsSkinLayout,
        itemId: String,
        newColSpan: Int,
        newRowSpan: Int,
    ): QsSkinLayout {
        val target = layout.items.firstOrNull { it.id == itemId } ?: return layout
        val cols = layout.columns.coerceIn(MIN_COLUMNS, MAX_COLUMNS)
        val (validColSpan, validRowSpan) = clampToValidSpan(newColSpan, newRowSpan, cols)
        val adjustedCol = target.col.coerceIn(0, (cols - validColSpan).coerceAtLeast(0))

        if (target.colSpan == validColSpan &&
            target.rowSpan == validRowSpan &&
            target.col == adjustedCol
        ) {
            return layout
        }

        val resized = target.copy(
            col = adjustedCol,
            colSpan = validColSpan,
            rowSpan = validRowSpan,
        )
        val others = layout.items.filter { it.id != itemId }
        val samePageOthers = others.filter { it.page == resized.page }
        val otherPages = others.filter { it.page != resized.page }

        val resolvedPage = reflowPageWithPinned(
            pinned = resized,
            pageItems = samePageOthers,
            cols = cols,
        )
        val combined = otherPages + resolvedPage
        val normalized = compactAndNormalize(combined, cols, layout.scrollMode, pinnedId = itemId)
        return layout.copy(columns = cols, items = normalized)
    }

    private fun buildColorOsDefault(tileSpecs: List<String>): QsSkinLayout {
        val items = ArrayList<QsLayoutItem>()
        // Zone A (page 0)
        items.add(QsLayoutItem("hero_wifi", QsBlockType.HERO, "wifi", page = 0, row = 0, col = 0, colSpan = 2, rowSpan = 1))
        items.add(QsLayoutItem("hero_bt", QsBlockType.HERO, "bt", page = 0, row = 0, col = 2, colSpan = 2, rowSpan = 1))
        items.add(QsLayoutItem("media", QsBlockType.MEDIA, "media", page = 0, row = 1, col = 0, colSpan = 2, rowSpan = 2))
        items.add(QsLayoutItem("brightness", QsBlockType.BRIGHTNESS, "brightness", page = 0, row = 1, col = 2, colSpan = 1, rowSpan = 2))
        items.add(QsLayoutItem("volume", QsBlockType.VOLUME, "volume", page = 0, row = 1, col = 3, colSpan = 1, rowSpan = 2))
        items.add(QsLayoutItem("ringer", QsBlockType.RINGER, "ringer", page = 0, row = 3, col = 0, colSpan = 2, rowSpan = 1))

        val extraTiles = tileSpecs.filterNot { it == "wifi" || it == "bt" }
        // First 2 extra tiles on Zone A row 3 (cols 2 and 3)
        extraTiles.take(2).forEachIndexed { idx, spec ->
            items.add(
                QsLayoutItem(
                    id = "tile_$spec",
                    type = QsBlockType.TILE,
                    spec = spec,
                    page = 0,
                    row = 3,
                    col = 2 + idx,
                    colSpan = 1,
                    rowSpan = 1,
                ),
            )
        }

        // Zone B (page >= 1): 12 tiles per page (3 rows x 4 cols)
        extraTiles.drop(2).forEachIndexed { idx, spec ->
            val page = 1 + (idx / COLOROS_ZONE_B_TILES_PER_PAGE)
            val inPage = idx % COLOROS_ZONE_B_TILES_PER_PAGE
            val row = inPage / DEFAULT_COLUMNS
            val col = inPage % DEFAULT_COLUMNS
            items.add(
                QsLayoutItem(
                    id = "tile_$spec",
                    type = QsBlockType.TILE,
                    spec = spec,
                    page = page,
                    row = row,
                    col = col,
                    colSpan = 1,
                    rowSpan = 1,
                ),
            )
        }

        return QsSkinLayout(
            style = COLOROS_STYLE,
            scrollMode = QsScrollMode.TWO_ZONE_PAGER,
            columns = DEFAULT_COLUMNS,
            items = items,
        )
    }

    private fun buildHyperOs4Default(style: String, tileSpecs: List<String>): QsSkinLayout {
        val items = ArrayList<QsLayoutItem>()
        // Row 0: Wi-Fi + Cellular heroes
        items.add(QsLayoutItem("hero_wifi", QsBlockType.HERO, "wifi", page = 0, row = 0, col = 0, colSpan = 2, rowSpan = 1))
        items.add(QsLayoutItem("hero_cell", QsBlockType.HERO, "cell", page = 0, row = 0, col = 2, colSpan = 2, rowSpan = 1))
        // Row 1..2: Media 2x2 + Brightness 1x2 + Volume 1x2
        items.add(QsLayoutItem("media", QsBlockType.MEDIA, "media", page = 0, row = 1, col = 0, colSpan = 2, rowSpan = 2))
        items.add(QsLayoutItem("brightness", QsBlockType.BRIGHTNESS, "brightness", page = 0, row = 1, col = 2, colSpan = 1, rowSpan = 2))
        items.add(QsLayoutItem("volume", QsBlockType.VOLUME, "volume", page = 0, row = 1, col = 3, colSpan = 1, rowSpan = 2))

        // Row 3+: remaining tileSpecs in 4-col rows (1x1)
        val extraTiles = tileSpecs.filterNot { it == "wifi" || it == "cell" }
        extraTiles.forEachIndexed { idx, spec ->
            items.add(
                QsLayoutItem(
                    id = "tile_$spec",
                    type = QsBlockType.TILE,
                    spec = spec,
                    page = 0,
                    row = 3 + (idx / DEFAULT_COLUMNS),
                    col = idx % DEFAULT_COLUMNS,
                    colSpan = 1,
                    rowSpan = 1,
                ),
            )
        }

        return QsSkinLayout(
            style = style,
            scrollMode = QsScrollMode.VERTICAL_SPRING,
            columns = DEFAULT_COLUMNS,
            items = items,
        )
    }

    /**
     * Places [pinned] on its page, shifts colliding items horizontally where possible (Stage 2),
     * and pushes remaining displaced items downward with cascade resolution (Stage 3).
     */
    private fun reflowPageWithPinned(
        pinned: QsLayoutItem,
        pageItems: List<QsLayoutItem>,
        cols: Int,
    ): List<QsLayoutItem> {
        val staticPlaced = ArrayList<QsLayoutItem>(pageItems.size + 1)
        staticPlaced.add(pinned)

        val colliding = ArrayList<QsLayoutItem>()
        for (item in pageItems.sortedWith(READING_ORDER)) {
            if (overlaps(pinned, item)) {
                colliding.add(item)
            } else {
                staticPlaced.add(item)
            }
        }

        // Stage 2: Attempt horizontal shift on the colliding item's current row.
        val stillDisplaced = ArrayList<QsLayoutItem>()
        for (item in colliding) {
            val maxCol = (cols - item.colSpan).coerceAtLeast(0)
            val candidateCols = (0..maxCol).sortedBy { abs(it - item.col) }
            var placedHorizontally = false
            for (c in candidateCols) {
                val candidate = item.copy(col = c)
                if (staticPlaced.none { overlaps(candidate, it) }) {
                    staticPlaced.add(candidate)
                    placedHorizontally = true
                    break
                }
            }
            if (!placedHorizontally) {
                stillDisplaced.add(item)
            }
        }

        if (stillDisplaced.isEmpty()) {
            return staticPlaced.sortedWith(READING_ORDER)
        }

        // Stage 3: Vertical push with cascade reflow.
        // Items at or below the push boundary that get hit are queued in reading order.
        val settled = ArrayList<QsLayoutItem>(staticPlaced.size + stillDisplaced.size)
        val queue = ArrayDeque<QsLayoutItem>()

        // Keep pinned and items strictly above the push start settled; push displaced items down.
        val minPushRow = pinned.row + pinned.rowSpan
        val pushCandidates = ArrayList<QsLayoutItem>()
        for (item in staticPlaced) {
            if (item.id == pinned.id || item.row + item.rowSpan <= pinned.row) {
                settled.add(item)
            } else {
                pushCandidates.add(item)
            }
        }

        for (item in stillDisplaced.sortedWith(READING_ORDER)) {
            queue.addLast(item.copy(row = max(item.row, minPushRow)))
        }

        // Place queued displaced items; if one collides with a lower static item, displace that too.
        val remainingStatic = pushCandidates.sortedWith(READING_ORDER).toMutableList()
        for (s in remainingStatic) {
            if (settled.none { overlaps(s, it) }) {
                settled.add(s)
            } else {
                queue.addLast(s)
            }
        }

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val slot = findFirstFreeSlot(
                item = current,
                occupied = settled,
                cols = cols,
                startRow = current.row.coerceAtLeast(0),
            )
            settled.add(slot)
        }

        return settled.sortedWith(READING_ORDER)
    }

    /**
     * Stage 4: Compacts empty rows on non-pinned pages, spills Zone B pages that exceed
     * [COLOROS_ZONE_B_ROWS_PER_PAGE] onto subsequent pages, and verifies zero overlaps.
     */
    private fun compactAndNormalize(
        items: List<QsLayoutItem>,
        cols: Int,
        scrollMode: QsScrollMode,
        pinnedId: String?,
    ): List<QsLayoutItem> {
        val byPage = items.groupBy { it.page }.toSortedMap()
        val result = ArrayList<QsLayoutItem>(items.size)
        val overflowQueue = ArrayList<QsLayoutItem>()

        val maxPage = byPage.keys.maxOrNull() ?: 0
        var page = 0
        while (page <= maxPage || overflowQueue.isNotEmpty()) {
            val existing = (byPage[page] ?: emptyList()).toMutableList()
            val incoming = overflowQueue.toList()
            overflowQueue.clear()

            if (existing.isEmpty() && incoming.isEmpty()) {
                page++
                continue
            }

            val placedOnPage = ArrayList<QsLayoutItem>(existing.size + incoming.size)
            // Keep existing non-overlapping items first (pinned first so it never moves).
            val sortedExisting = existing.sortedWith(
                compareByDescending<QsLayoutItem> { it.id == pinnedId }
                    .thenComparing(READING_ORDER),
            )
            for (item in sortedExisting) {
                val clamped = item.copy(
                    page = page,
                    row = item.row.coerceAtLeast(0),
                    col = item.col.coerceIn(0, (cols - item.colSpan).coerceAtLeast(0)),
                )
                if (placedOnPage.none { overlaps(clamped, it) }) {
                    placedOnPage.add(clamped)
                } else {
                    placedOnPage.add(findFirstFreeSlot(clamped, placedOnPage, cols, clamped.row))
                }
            }

            // Place any items spilled from the previous Zone B page.
            for (spilled in incoming.sortedWith(READING_ORDER)) {
                val reset = spilled.copy(page = page, row = 0, col = 0)
                placedOnPage.add(findFirstFreeSlot(reset, placedOnPage, cols, startRow = 0))
            }

            // Collapse completely empty rows on pages that don't contain the pinned item,
            // or above all items on Zone B pages.
            val compacted = if (placedOnPage.none { it.id == pinnedId }) {
                collapseEmptyRows(placedOnPage)
            } else {
                placedOnPage
            }

            // For TWO_ZONE_PAGER Zone B (page >= 1), enforce 3-row page cap and spill overflow.
            if (scrollMode == QsScrollMode.TWO_ZONE_PAGER && page >= 1) {
                for (item in compacted.sortedWith(READING_ORDER)) {
                    if (item.row + item.rowSpan > COLOROS_ZONE_B_ROWS_PER_PAGE &&
                        item.id != pinnedId
                    ) {
                        overflowQueue.add(item)
                    } else {
                        result.add(item)
                    }
                }
            } else {
                result.addAll(compacted)
            }

            page++
        }

        return result.sortedWith(PAGE_READING_ORDER)
    }

    private fun resolveAllOverlaps(
        items: List<QsLayoutItem>,
        columns: Int,
        scrollMode: QsScrollMode,
    ): List<QsLayoutItem> {
        val byPage = items.groupBy { it.page }.toSortedMap()
        val resolved = ArrayList<QsLayoutItem>(items.size)
        for ((page, pageItems) in byPage) {
            val placed = ArrayList<QsLayoutItem>(pageItems.size)
            for (item in pageItems.sortedWith(READING_ORDER)) {
                val clamped = item.copy(
                    page = page,
                    row = item.row.coerceAtLeast(0),
                    col = item.col.coerceIn(0, (columns - item.colSpan).coerceAtLeast(0)),
                )
                if (placed.none { overlaps(clamped, it) }) {
                    placed.add(clamped)
                } else {
                    placed.add(findFirstFreeSlot(clamped, placed, columns, clamped.row))
                }
            }
            resolved.addAll(placed)
        }
        return compactAndNormalize(resolved, columns, scrollMode, pinnedId = null)
    }

    private fun collapseEmptyRows(items: List<QsLayoutItem>): List<QsLayoutItem> {
        if (items.isEmpty()) return items
        val maxRow = items.maxOf { it.row + it.rowSpan - 1 }
        val rowOccupied = BooleanArray(maxRow + 1)
        for (item in items) {
            for (r in item.row until (item.row + item.rowSpan)) {
                if (r in rowOccupied.indices) rowOccupied[r] = true
            }
        }
        val rowShift = IntArray(maxRow + 1)
        var emptyCount = 0
        for (r in rowOccupied.indices) {
            if (!rowOccupied[r]) emptyCount++
            rowShift[r] = emptyCount
        }
        if (emptyCount == 0) return items
        return items.map { item ->
            val shift = rowShift[item.row.coerceIn(0, maxRow)]
            if (shift > 0) item.copy(row = (item.row - shift).coerceAtLeast(0)) else item
        }
    }

    private fun findFirstFreeSlot(
        item: QsLayoutItem,
        occupied: List<QsLayoutItem>,
        cols: Int,
        startRow: Int,
    ): QsLayoutItem {
        val maxCol = (cols - item.colSpan).coerceAtLeast(0)
        var r = startRow.coerceAtLeast(0)
        while (true) {
            for (c in 0..maxCol) {
                val candidate = item.copy(row = r, col = c)
                if (occupied.none { overlaps(candidate, it) }) {
                    return candidate
                }
            }
            r++
        }
    }

    private fun overlaps(a: QsLayoutItem, b: QsLayoutItem): Boolean {
        if (a.page != b.page) return false
        val colOverlap = a.col < (b.col + b.colSpan) && (a.col + a.colSpan) > b.col
        val rowOverlap = a.row < (b.row + b.rowSpan) && (a.row + a.rowSpan) > b.row
        return colOverlap && rowOverlap
    }

    private fun clampToValidSpan(
        requestedColSpan: Int,
        requestedRowSpan: Int,
        columns: Int,
    ): Pair<Int, Int> {
        val fitting = VALID_SPANS.filter { (c, _) -> c <= columns }
        val exact = fitting.firstOrNull { (c, r) -> c == requestedColSpan && r == requestedRowSpan }
        if (exact != null) return exact

        val clampedC = requestedColSpan.coerceIn(1, columns)
        val clampedR = requestedRowSpan.coerceIn(1, 2)
        return fitting.minByOrNull { (c, r) -> abs(c - clampedC) * 2 + abs(r - clampedR) }
            ?: (1 to 1)
    }

    private fun resolveLayoutObject(json: JSONObject, normalizedStyle: String): JSONObject? {
        val layouts = json.optJSONObject("layouts")
        if (layouts != null) {
            layouts.optJSONObject(normalizedStyle)?.let { return it }
            val keys = layouts.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (normalizeStyle(key) == normalizedStyle) {
                    layouts.optJSONObject(key)?.let { return it }
                }
            }
            return null
        }
        return if (json.has("items")) json else null
    }

    private fun normalizeStyle(style: String): String =
        when (val s = style.trim().lowercase()) {
            "cos", COLOROS_STYLE -> COLOROS_STYLE
            "hyperos", HYPEROS4_STYLE -> HYPEROS4_STYLE
            else -> s
        }

    private fun defaultScrollModeFor(normalizedStyle: String): QsScrollMode =
        if (normalizedStyle == COLOROS_STYLE) {
            QsScrollMode.TWO_ZONE_PAGER
        } else {
            QsScrollMode.VERTICAL_SPRING
        }

    private fun parseScrollMode(raw: String, fallback: QsScrollMode): QsScrollMode {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return fallback
        return QsScrollMode.entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
            ?: fallback
    }

    private fun parseBlockType(raw: String): QsBlockType? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return QsBlockType.entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
    }

    private val READING_ORDER: Comparator<QsLayoutItem> =
        compareBy<QsLayoutItem> { it.row }.thenBy { it.col }.thenBy { it.id }

    private val PAGE_READING_ORDER: Comparator<QsLayoutItem> =
        compareBy<QsLayoutItem> { it.page }.thenBy { it.row }.thenBy { it.col }.thenBy { it.id }
}
