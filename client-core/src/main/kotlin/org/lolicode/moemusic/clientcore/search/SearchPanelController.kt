package org.lolicode.moemusic.clientcore.search

import org.lolicode.moemusic.api.model.SelectionEntry
import org.lolicode.moemusic.clientcore.playback.CachedSearchTabState

/**
 * Stateless pagination and empty-filter refill rules shared between Minecraft and Terminal clients.
 */
object RemoteSearchPaging {

    const val DEFAULT_MAX_EMPTY_FILTER_REFILLS: Int = 2

    /** Normalizes a page's reported total when upstream omits total (0) for a non-empty page. */
    fun effectiveTotal(reportedTotal: Int, offset: Int, pageCount: Int): Int {
        val normalizedOffset = offset.coerceAtLeast(0)
        return if (reportedTotal == 0 && pageCount > 0) {
            (normalizedOffset + pageCount).coerceAtLeast(pageCount)
        } else {
            reportedTotal
        }
    }

    /** Merges a freshly fetched page into [existing] at [offset] and bounds to [effectiveTotal]. */
    fun mergePage(
        existing: List<SelectionEntry>,
        offset: Int,
        page: List<SelectionEntry>,
        effectiveTotal: Int,
    ): List<SelectionEntry> {
        val merged = when {
            offset <= 0 -> page
            offset <= existing.size -> existing.take(offset) + page
            else -> existing + page
        }
        return if (effectiveTotal >= 0 && effectiveTotal < merged.size) {
            merged.take(effectiveTotal)
        } else {
            merged
        }
    }

    /**
     * Computes the updated consecutive zero-visible-row refill streak for remote search paging.
     *
     * Page 0 (`offset <= 0`) always resets the streak to 0. Subsequent non-empty pages that add
     * at least one visible row reset the streak to 0; non-empty pages that add zero visible rows
     * increment the streak by 1 so client-side content filters cannot trigger unbounded remote loops.
     */
    fun nextConsecutiveEmptyFilterRefills(
        previousConsecutive: Int,
        offset: Int,
        pageEntryCount: Int,
        addedVisibleRows: Int,
    ): Int {
        if (offset <= 0) return 0
        if (addedVisibleRows > 0) return 0
        return if (pageEntryCount > 0) previousConsecutive + 1 else previousConsecutive
    }

    /**
     * Returns true when client list navigation has reached the prefetch threshold or when a
     * non-empty raw page was completely filtered out.
     *
     * Pass `scrollOffset + visibleRows` for viewport-driven lists (Minecraft GUI) or
     * `selectedIndex` for focus-driven lists (Terminal TUI).
     */
    fun shouldPrefetch(
        visibleCount: Int,
        rawCount: Int,
        hasMore: Boolean,
        cursorEndIndex: Int,
        prefetchThreshold: Int,
    ): Boolean {
        if (!hasMore) return false
        if (visibleCount == 0) return rawCount > 0
        return cursorEndIndex >= visibleCount - prefetchThreshold
    }
}

sealed interface SearchPanelMode {
    data object Idle : SearchPanelMode

    data class RemoteSearch(
        val query: String,
        val sourceId: String,
        val consecutiveEmptyFilterRefills: Int = 0,
        val dragRequestedRemotePage: Boolean = false,
    ) : SearchPanelMode

    /**
     * Server-returned selection choices (e.g. playlists, albums, multi-part videos).
     *
     * [sessionId] may be `null` for single-page choice lists or legacy v2 servers; a `null`
     * sessionId still keeps the panel in selection mode and simply prevents further page fetches.
     */
    data class SelectionSession(
        val sessionId: String?,
        val sourceId: String = "",
        val deferredScrollOffset: Int? = null,
    ) : SearchPanelMode
}

sealed interface SearchPageCommand {
    data class FetchRemoteSearch(
        val query: String,
        val sourceId: String,
        val offset: Int,
        val limit: Int,
        val fromDrag: Boolean = false,
    ) : SearchPageCommand

    data class FetchSelectionPage(
        val sessionId: String,
        val offset: Int,
        val limit: Int,
    ) : SearchPageCommand
}

data class PageResponseOutcome(
    val accepted: Boolean,
    val nextCommand: SearchPageCommand? = null,
)

/**
 * Narrow, UI-agnostic state machine for the search/selection track list panel.
 *
 * Owns only list mode (`Idle` / `RemoteSearch` / `SelectionSession`), raw & filtered rows,
 * pagination cursors, scroll offset, request tracking, drag-latching, and remote empty-filter
 * refill capping. UI screens remain responsible for text inputs, error/success banners, menus,
 * and selected dropdown state.
 */
class SearchPanelController(
    val pageSize: Int = 20,
    val prefetchThreshold: Int = 2,
    val maxRemoteEmptyFilterRefills: Int = RemoteSearchPaging.DEFAULT_MAX_EMPTY_FILTER_REFILLS,
) {
    var mode: SearchPanelMode = SearchPanelMode.Idle
        private set

    var rawEntries: List<SelectionEntry> = emptyList()
        private set

    var visibleEntries: List<SelectionEntry> = emptyList()
        private set

    var total: Int = 0
        private set

    var hasMore: Boolean = false
        private set

    var scrollOffset: Int = 0
        private set

    var loading: Boolean = false
        private set

    private var pendingSearchRequestId: Long? = null
    private var pendingSelectionPageRequestId: Long? = null

    val isSelectionMode: Boolean
        get() = mode is SearchPanelMode.SelectionSession

    val selectionSessionId: String?
        get() = (mode as? SearchPanelMode.SelectionSession)?.sessionId

    val query: String
        get() = (mode as? SearchPanelMode.RemoteSearch)?.query.orEmpty()

    val resultSourceId: String
        get() = when (val current = mode) {
            is SearchPanelMode.RemoteSearch -> current.sourceId
            is SearchPanelMode.SelectionSession -> current.sourceId
            SearchPanelMode.Idle -> ""
        }

    fun effectiveTotalCount(): Int = when {
        total > 0 -> total
        total == 0 && rawEntries.isNotEmpty() -> rawEntries.size
        total >= 0 -> total
        rawEntries.isNotEmpty() -> rawEntries.size
        else -> 0
    }

    fun maxLoadedScrollOffset(visibleRows: Int): Int =
        (visibleEntries.size - visibleRows.coerceAtLeast(0)).coerceAtLeast(0)

    fun maxAbsoluteScrollOffset(visibleRows: Int, totalCount: Int = effectiveTotalCount()): Int =
        (totalCount - visibleRows.coerceAtLeast(0)).coerceAtLeast(0)

    fun currentAbsoluteScrollOffset(visibleRows: Int): Int =
        scrollOffset.coerceIn(0, maxAbsoluteScrollOffset(visibleRows))

    /**
     * Begins a fresh remote search from offset 0, clearing any previous selection session or
     * remote refill streak. Call [markRequestDispatched] with the resulting packet request id.
     */
    fun beginRemoteSearch(query: String, sourceId: String): SearchPageCommand.FetchRemoteSearch {
        mode = SearchPanelMode.RemoteSearch(query = query, sourceId = sourceId)
        rawEntries = emptyList()
        visibleEntries = emptyList()
        total = -1
        hasMore = false
        scrollOffset = 0
        loading = false
        pendingSearchRequestId = null
        pendingSelectionPageRequestId = null
        return SearchPageCommand.FetchRemoteSearch(
            query = query,
            sourceId = sourceId,
            offset = 0,
            limit = pageSize,
        )
    }

    /** Records whether [command] was successfully sent (`requestId != null`) or rejected (`null`). */
    fun markRequestDispatched(command: SearchPageCommand, requestId: Long?) {
        when (command) {
            is SearchPageCommand.FetchRemoteSearch -> {
                if (requestId != null) {
                    loading = true
                    pendingSearchRequestId = requestId
                    if (command.fromDrag) {
                        val remote = mode as? SearchPanelMode.RemoteSearch
                        if (remote != null) {
                            mode = remote.copy(dragRequestedRemotePage = true)
                        }
                    }
                } else {
                    loading = false
                    pendingSearchRequestId = null
                }
            }

            is SearchPageCommand.FetchSelectionPage -> {
                if (requestId != null) {
                    loading = true
                    pendingSelectionPageRequestId = requestId
                } else {
                    loading = false
                    pendingSelectionPageRequestId = null
                    clearDeferredScrollOffset()
                }
            }
        }
    }

    fun onDragStarted() {
        resetDragLatch()
    }

    fun onDragEnded() {
        resetDragLatch()
    }

    fun clear() {
        mode = SearchPanelMode.Idle
        rawEntries = emptyList()
        visibleEntries = emptyList()
        total = 0
        hasMore = false
        scrollOffset = 0
        loading = false
        pendingSearchRequestId = null
        pendingSelectionPageRequestId = null
    }

    fun canLoadMore(canSearch: Boolean, selectedSourceId: String?): Boolean {
        if (loading) return false
        return when (val current = mode) {
            is SearchPanelMode.SelectionSession -> current.sessionId != null && hasMore
            is SearchPanelMode.RemoteSearch -> canSearch &&
                current.query.isNotBlank() &&
                hasMore &&
                current.sourceId.isNotBlank() &&
                current.sourceId == selectedSourceId.orEmpty()
            SearchPanelMode.Idle -> false
        }
    }

    fun maybeLoadMore(
        visibleRows: Int,
        canSearch: Boolean,
        selectedSourceId: String?,
        fromDrag: Boolean = false,
    ): SearchPageCommand? {
        if (!canLoadMore(canSearch, selectedSourceId)) return null
        val current = mode
        if (current is SearchPanelMode.RemoteSearch &&
            current.consecutiveEmptyFilterRefills >= maxRemoteEmptyFilterRefills
        ) {
            return null
        }
        val shouldFetch = RemoteSearchPaging.shouldPrefetch(
            visibleCount = visibleEntries.size,
            rawCount = rawEntries.size,
            hasMore = hasMore,
            cursorEndIndex = scrollOffset + visibleRows.coerceAtLeast(0),
            prefetchThreshold = prefetchThreshold,
        )
        if (!shouldFetch) return null
        return nextPageCommand(selectedSourceId, fromDrag = fromDrag)
    }

    fun scrollTo(
        targetOffset: Int,
        visibleRows: Int,
        fromDrag: Boolean,
        canSearch: Boolean,
        selectedSourceId: String?,
    ): SearchPageCommand? {
        val previousOffset = currentAbsoluteScrollOffset(visibleRows)
        val clampedTarget = targetOffset.coerceIn(0, maxAbsoluteScrollOffset(visibleRows))
        if (rawEntries.isEmpty()) {
            scrollOffset = 0
            clearDeferredScrollOffset()
            return null
        }

        val loadedMaxOffset = maxLoadedScrollOffset(visibleRows)
        if (clampedTarget <= loadedMaxOffset) {
            clearDeferredScrollOffset()
            scrollOffset = clampedTarget
            val remote = mode as? SearchPanelMode.RemoteSearch
            val blockedByDragLatch = fromDrag && remote != null && remote.dragRequestedRemotePage
            return if (clampedTarget > previousOffset && !blockedByDragLatch) {
                maybeLoadMore(
                    visibleRows = visibleRows,
                    canSearch = canSearch,
                    selectedSourceId = selectedSourceId,
                    fromDrag = fromDrag,
                )
            } else {
                null
            }
        }

        return when (val current = mode) {
            is SearchPanelMode.RemoteSearch -> {
                // Remote search hits upstream APIs: cap dragging past loaded rows to at most one
                // next-page fetch per drag gesture and never queue deferred multi-page chasing.
                scrollOffset = loadedMaxOffset
                val allowedByDrag = !(fromDrag && current.dragRequestedRemotePage)
                val allowedByRefillCap = !fromDrag || current.consecutiveEmptyFilterRefills < maxRemoteEmptyFilterRefills
                if (allowedByDrag && allowedByRefillCap && canLoadMore(canSearch, selectedSourceId)) {
                    nextPageCommand(selectedSourceId, fromDrag = fromDrag)
                } else {
                    null
                }
            }

            is SearchPanelMode.SelectionSession -> {
                if (current.sessionId == null) {
                    scrollOffset = loadedMaxOffset
                    mode = current.copy(deferredScrollOffset = null)
                    return null
                }
                if (loading) {
                    mode = current.copy(deferredScrollOffset = clampedTarget)
                    return null
                }
                scrollOffset = loadedMaxOffset
                if (canLoadMore(canSearch, selectedSourceId)) {
                    mode = current.copy(deferredScrollOffset = clampedTarget)
                    nextPageCommand(selectedSourceId, fromDrag = false)
                } else {
                    mode = current.copy(deferredScrollOffset = null)
                    null
                }
            }

            SearchPanelMode.Idle -> {
                scrollOffset = loadedMaxOffset
                null
            }
        }
    }

    fun onRemoteSearchResponse(
        requestId: Long,
        query: String,
        sourceId: String,
        entries: List<SelectionEntry>,
        offset: Int,
        reportedTotal: Int,
        hasMore: Boolean,
        failure: String?,
        visibleRows: Int,
        canSearch: Boolean,
        selectedSourceId: String?,
        filter: (List<SelectionEntry>) -> List<SelectionEntry>,
    ): PageResponseOutcome {
        if (pendingSearchRequestId != requestId) {
            return PageResponseOutcome(accepted = false)
        }
        pendingSearchRequestId = null
        pendingSelectionPageRequestId = null
        loading = false

        val previousRemote = mode as? SearchPanelMode.RemoteSearch
        val effectiveSourceId = sourceId.ifBlank { selectedSourceId.orEmpty() }
        if (!failure.isNullOrEmpty()) {
            mode = SearchPanelMode.RemoteSearch(
                query = query,
                sourceId = effectiveSourceId,
                consecutiveEmptyFilterRefills = if (offset <= 0) 0 else previousRemote?.consecutiveEmptyFilterRefills ?: 0,
                dragRequestedRemotePage = previousRemote?.dragRequestedRemotePage ?: false,
            )
            return PageResponseOutcome(accepted = true)
        }

        val effectiveTotal = RemoteSearchPaging.effectiveTotal(reportedTotal, offset, entries.size)
        val previousVisibleCount = if (offset <= 0) 0 else visibleEntries.size
        val previousStreak = if (offset <= 0) 0 else previousRemote?.consecutiveEmptyFilterRefills ?: 0
        rawEntries = RemoteSearchPaging.mergePage(rawEntries, offset, entries, effectiveTotal)
        total = effectiveTotal
        this.hasMore = hasMore
        visibleEntries = filter(rawEntries)
        scrollOffset = scrollOffset.coerceIn(0, maxLoadedScrollOffset(visibleRows))

        val addedVisibleRows = visibleEntries.size - previousVisibleCount
        val nextStreak = RemoteSearchPaging.nextConsecutiveEmptyFilterRefills(
            previousConsecutive = previousStreak,
            offset = offset,
            pageEntryCount = entries.size,
            addedVisibleRows = addedVisibleRows,
        )
        val dragLatched = previousRemote?.dragRequestedRemotePage ?: false
        mode = SearchPanelMode.RemoteSearch(
            query = query,
            sourceId = effectiveSourceId,
            consecutiveEmptyFilterRefills = nextStreak,
            dragRequestedRemotePage = dragLatched,
        )

        val nextCommand = if (entries.isNotEmpty() && !dragLatched) {
            maybeLoadMore(
                visibleRows = visibleRows,
                canSearch = canSearch,
                selectedSourceId = effectiveSourceId,
            )
        } else {
            null
        }
        return PageResponseOutcome(accepted = true, nextCommand = nextCommand)
    }

    fun openSelectionChoices(
        sessionId: String?,
        entries: List<SelectionEntry>,
        offset: Int,
        reportedTotal: Int,
        hasMore: Boolean,
        visibleRows: Int,
        filter: (List<SelectionEntry>) -> List<SelectionEntry>,
    ): SearchPageCommand? {
        loading = false
        pendingSearchRequestId = null
        pendingSelectionPageRequestId = null

        val normalizedOffset = offset.coerceAtLeast(0)
        val merged = if (normalizedOffset == 0) {
            entries
        } else {
            val copy = rawEntries.toMutableList()
            for ((index, entry) in entries.withIndex()) {
                val targetIndex = normalizedOffset + index
                if (targetIndex < copy.size) {
                    copy[targetIndex] = entry
                } else {
                    copy.add(entry)
                }
            }
            copy
        }
        val effectiveTotal = if (reportedTotal == 0 && entries.isNotEmpty()) {
            (normalizedOffset + entries.size).coerceAtLeast(merged.size)
        } else {
            reportedTotal
        }
        rawEntries = if (effectiveTotal >= 0 && effectiveTotal < merged.size) {
            merged.take(effectiveTotal)
        } else {
            merged
        }
        total = effectiveTotal
        this.hasMore = hasMore
        scrollOffset = 0
        mode = SearchPanelMode.SelectionSession(
            sessionId = sessionId,
            sourceId = entries.firstOrNull()?.sourceId.orEmpty(),
            deferredScrollOffset = null,
        )
        return reapplyFilter(
            visibleRows = visibleRows,
            canSearch = false,
            selectedSourceId = null,
            allowAutoRefill = true,
            filter = filter,
        )
    }

    fun onSelectionPageResponse(
        requestId: Long,
        sessionId: String?,
        entries: List<SelectionEntry>,
        offset: Int,
        reportedTotal: Int,
        hasMore: Boolean,
        failure: String?,
        visibleRows: Int,
        filter: (List<SelectionEntry>) -> List<SelectionEntry>,
    ): PageResponseOutcome {
        if (pendingSelectionPageRequestId != requestId) {
            return PageResponseOutcome(accepted = false)
        }
        pendingSelectionPageRequestId = null
        loading = false

        val currentSelection = mode as? SearchPanelMode.SelectionSession
        if (!failure.isNullOrEmpty()) {
            if (currentSelection != null) {
                mode = currentSelection.copy(deferredScrollOffset = null)
            }
            return PageResponseOutcome(accepted = true)
        }

        val effectiveSessionId = sessionId?.ifEmpty { null } ?: currentSelection?.sessionId
        val effectiveTotal = RemoteSearchPaging.effectiveTotal(reportedTotal, offset, entries.size)
        rawEntries = RemoteSearchPaging.mergePage(rawEntries, offset, entries, effectiveTotal)
        total = effectiveTotal
        this.hasMore = hasMore
        visibleEntries = filter(rawEntries)
        val loadedMaxOffset = maxLoadedScrollOffset(visibleRows)
        scrollOffset = scrollOffset.coerceIn(0, loadedMaxOffset)

        val deferredOffset = currentSelection?.deferredScrollOffset
        val effectiveSourceId = currentSelection?.sourceId.orEmpty()
            .ifBlank { entries.firstOrNull()?.sourceId.orEmpty() }

        if (deferredOffset != null) {
            val canKeepChasing = entries.isNotEmpty() &&
                effectiveSessionId != null &&
                deferredOffset > loadedMaxOffset &&
                hasMore
            return if (canKeepChasing) {
                scrollOffset = loadedMaxOffset
                mode = SearchPanelMode.SelectionSession(
                    sessionId = effectiveSessionId,
                    sourceId = effectiveSourceId,
                    deferredScrollOffset = deferredOffset,
                )
                PageResponseOutcome(
                    accepted = true,
                    nextCommand = SearchPageCommand.FetchSelectionPage(
                        sessionId = effectiveSessionId,
                        offset = rawEntries.size,
                        limit = pageSize,
                    ),
                )
            } else {
                scrollOffset = deferredOffset.coerceIn(0, loadedMaxOffset)
                mode = SearchPanelMode.SelectionSession(
                    sessionId = effectiveSessionId,
                    sourceId = effectiveSourceId,
                    deferredScrollOffset = null,
                )
                val nextCommand = if (entries.isNotEmpty()) {
                    maybeLoadMore(visibleRows = visibleRows, canSearch = false, selectedSourceId = null)
                } else {
                    null
                }
                PageResponseOutcome(accepted = true, nextCommand = nextCommand)
            }
        }

        mode = SearchPanelMode.SelectionSession(
            sessionId = effectiveSessionId,
            sourceId = effectiveSourceId,
            deferredScrollOffset = null,
        )
        val nextCommand = if (entries.isNotEmpty()) {
            maybeLoadMore(visibleRows = visibleRows, canSearch = false, selectedSourceId = null)
        } else {
            null
        }
        return PageResponseOutcome(accepted = true, nextCommand = nextCommand)
    }

    fun reapplyFilter(
        visibleRows: Int,
        canSearch: Boolean,
        selectedSourceId: String?,
        allowAutoRefill: Boolean,
        filter: (List<SelectionEntry>) -> List<SelectionEntry>,
    ): SearchPageCommand? {
        visibleEntries = filter(rawEntries)
        scrollOffset = scrollOffset.coerceIn(0, maxLoadedScrollOffset(visibleRows))
        if (allowAutoRefill && visibleEntries.isEmpty() && rawEntries.isNotEmpty() && hasMore) {
            return maybeLoadMore(
                visibleRows = visibleRows,
                canSearch = canSearch,
                selectedSourceId = selectedSourceId,
            )
        }
        return null
    }

    fun toCachedState(
        fallbackSourceId: String,
        failure: String?,
    ): CachedSearchTabState? {
        val currentQuery = query
        val sessionId = selectionSessionId
        if (currentQuery.isBlank() && visibleEntries.isEmpty() && failure.isNullOrBlank() && sessionId == null && !isSelectionMode) {
            return null
        }
        return CachedSearchTabState(
            query = currentQuery,
            sourceId = resultSourceId.ifBlank { fallbackSourceId },
            entries = rawEntries,
            total = total,
            hasMore = hasMore,
            failure = failure,
            selectionSessionId = sessionId,
        )
    }

    /**
     * Restores cached search/selection list state without triggering automatic remote refills.
     * Returns `true` when the cached list entries were restored, `false` when skipped because
     * the cached remote source is no longer available.
     */
    fun restoreCachedState(
        cached: CachedSearchTabState,
        selectableSourceIds: Set<String>,
        fallbackSourceId: String,
        visibleRows: Int,
        filter: (List<SelectionEntry>) -> List<SelectionEntry>,
    ): Boolean {
        val isCachedSelection = cached.selectionSessionId != null ||
            (cached.query.isBlank() && cached.entries.isNotEmpty())
        val canRestore = isCachedSelection ||
            selectableSourceIds.isEmpty() ||
            cached.sourceId.isBlank() ||
            cached.sourceId in selectableSourceIds
        if (!canRestore) return false

        val effectiveSourceId = cached.sourceId.ifBlank { fallbackSourceId }
        rawEntries = cached.entries
        total = cached.total
        hasMore = cached.hasMore
        loading = false
        pendingSearchRequestId = null
        pendingSelectionPageRequestId = null
        mode = when {
            isCachedSelection -> SearchPanelMode.SelectionSession(
                sessionId = cached.selectionSessionId,
                sourceId = effectiveSourceId,
                deferredScrollOffset = null,
            )

            cached.query.isNotBlank() || !cached.failure.isNullOrBlank() -> SearchPanelMode.RemoteSearch(
                query = cached.query,
                sourceId = effectiveSourceId,
            )

            else -> SearchPanelMode.Idle
        }
        reapplyFilter(
            visibleRows = visibleRows,
            canSearch = false,
            selectedSourceId = effectiveSourceId,
            allowAutoRefill = false,
            filter = filter,
        )
        return true
    }

    private fun nextPageCommand(selectedSourceId: String?, fromDrag: Boolean): SearchPageCommand? = when (val current = mode) {
        is SearchPanelMode.SelectionSession -> current.sessionId?.let { id ->
            SearchPageCommand.FetchSelectionPage(
                sessionId = id,
                offset = rawEntries.size,
                limit = pageSize,
            )
        }

        is SearchPanelMode.RemoteSearch -> {
            val sourceId = selectedSourceId?.takeIf { it.isNotBlank() } ?: return null
            SearchPageCommand.FetchRemoteSearch(
                query = current.query,
                sourceId = sourceId,
                offset = rawEntries.size,
                limit = pageSize,
                fromDrag = fromDrag,
            )
        }

        SearchPanelMode.Idle -> null
    }

    private fun resetDragLatch() {
        val remote = mode as? SearchPanelMode.RemoteSearch ?: return
        if (remote.dragRequestedRemotePage) {
            mode = remote.copy(dragRequestedRemotePage = false)
        }
    }

    private fun clearDeferredScrollOffset() {
        val selection = mode as? SearchPanelMode.SelectionSession ?: return
        if (selection.deferredScrollOffset != null) {
            mode = selection.copy(deferredScrollOffset = null)
        }
    }
}
