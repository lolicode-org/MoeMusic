package org.lolicode.moemusic.clientcore.search

import org.lolicode.moemusic.api.model.SelectionEntry
import org.lolicode.moemusic.api.model.SelectionEntryKind
import org.lolicode.moemusic.clientcore.playback.CachedSearchTabState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchPanelControllerTest {

    private fun entry(id: String, sourceId: String = "bili"): SelectionEntry = SelectionEntry(
        selectionId = id,
        title = "Title $id",
        artists = emptyList(),
        durationMs = 60_000L,
    ) {
        this.sourceId = sourceId
        kind = SelectionEntryKind.TRACK
    }

    @Test
    fun `remote search clears stale selection session and caps consecutive empty filtered refills`() {
        val panel = SearchPanelController(pageSize = 20, prefetchThreshold = 2, maxRemoteEmptyFilterRefills = 2)

        // Start in a multi-page selection session.
        panel.openSelectionChoices(
            sessionId = "sess-1",
            entries = (1..5).map { entry("sel-$it") },
            offset = 0,
            reportedTotal = 40,
            hasMore = true,
            visibleRows = 5,
            filter = { it },
        )
        assertTrue(panel.isSelectionMode)
        assertEquals("sess-1", panel.selectionSessionId)

        // Starting a remote search clears the selection session completely.
        val req0 = panel.beginRemoteSearch(query = "hello", sourceId = "bili")
        assertFalse(panel.isSelectionMode)
        assertNull(panel.selectionSessionId)
        panel.markRequestDispatched(req0, requestId = 10L)

        // Page 0 returns 20 items, all filtered out -> auto-refill triggers page 1 (offset=20).
        val out0 = panel.onRemoteSearchResponse(
            requestId = 10L,
            query = "hello",
            sourceId = "bili",
            entries = (1..20).map { entry("r0-$it") },
            offset = 0,
            reportedTotal = 100,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            filter = { emptyList() },
        )
        assertTrue(out0.accepted)
        val req1 = assertIs<SearchPageCommand.FetchRemoteSearch>(out0.nextCommand)
        assertEquals(20, req1.offset)
        panel.markRequestDispatched(req1, requestId = 11L)

        // Page 1 returns 20 filtered items -> streak=1 < 2 -> triggers page 2 (offset=40).
        val out1 = panel.onRemoteSearchResponse(
            requestId = 11L,
            query = "hello",
            sourceId = "bili",
            entries = (1..20).map { entry("r1-$it") },
            offset = 20,
            reportedTotal = 100,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            filter = { emptyList() },
        )
        val req2 = assertIs<SearchPageCommand.FetchRemoteSearch>(out1.nextCommand)
        assertEquals(40, req2.offset)
        panel.markRequestDispatched(req2, requestId = 12L)

        // Page 2 returns 20 filtered items -> streak=2 >= 2 -> auto-refill stops!
        val out2 = panel.onRemoteSearchResponse(
            requestId = 12L,
            query = "hello",
            sourceId = "bili",
            entries = (1..20).map { entry("r2-$it") },
            offset = 40,
            reportedTotal = 100,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            filter = { emptyList() },
        )
        assertTrue(out2.accepted)
        assertNull(out2.nextCommand, "must stop auto-refilling after 2 consecutive zero-visible-row pages")
    }

    @Test
    fun `scrollbar drag latches to at most one remote search page per drag gesture`() {
        val panel = SearchPanelController(pageSize = 20, prefetchThreshold = 2)
        val req0 = panel.beginRemoteSearch("test", "bili")
        panel.markRequestDispatched(req0, 1L)
        panel.onRemoteSearchResponse(
            requestId = 1L,
            query = "test",
            sourceId = "bili",
            entries = (1..20).map { entry("t-$it") },
            offset = 0,
            reportedTotal = 100,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            filter = { it },
        )

        panel.onDragStarted()
        val dragCmd1 = panel.scrollTo(
            targetOffset = 50,
            visibleRows = 5,
            fromDrag = true,
            canSearch = true,
            selectedSourceId = "bili",
        )
        val fetch1 = assertIs<SearchPageCommand.FetchRemoteSearch>(dragCmd1)
        assertTrue(fetch1.fromDrag)
        panel.markRequestDispatched(fetch1, 2L)

        // Page 1 returns while user is still dragging.
        panel.onRemoteSearchResponse(
            requestId = 2L,
            query = "test",
            sourceId = "bili",
            entries = (21..40).map { entry("t-$it") },
            offset = 20,
            reportedTotal = 100,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            filter = { it },
        )

        // Further drag updates in the same gesture must NOT trigger a second remote page.
        val dragCmd2 = panel.scrollTo(
            targetOffset = 80,
            visibleRows = 5,
            fromDrag = true,
            canSearch = true,
            selectedSourceId = "bili",
        )
        assertNull(dragCmd2)

        // Releasing and starting a new drag allows one more remote page fetch.
        panel.onDragEnded()
        panel.onDragStarted()
        val dragCmd3 = panel.scrollTo(
            targetOffset = 80,
            visibleRows = 5,
            fromDrag = true,
            canSearch = true,
            selectedSourceId = "bili",
        )
        val fetch3 = assertIs<SearchPageCommand.FetchRemoteSearch>(dragCmd3)
        assertEquals(40, fetch3.offset)
    }

    @Test
    fun `single-page selection choices with null sessionId stay in SelectionSession mode`() {
        val panel = SearchPanelController()
        val choices = (1..4).map { entry("part-$it") }
        val cmd = panel.openSelectionChoices(
            sessionId = null,
            entries = choices,
            offset = 0,
            reportedTotal = 4,
            hasMore = false,
            visibleRows = 5,
            filter = { it },
        )
        assertNull(cmd)
        assertTrue(panel.isSelectionMode)
        assertNull(panel.selectionSessionId)
        assertEquals(4, panel.visibleEntries.size)

        // Reapplying filter keeps selection mode intact and updates visible entries.
        val filterCmd = panel.reapplyFilter(
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            allowAutoRefill = true,
            filter = { list -> list.filter { it.selectionId != "part-2" } },
        )
        assertNull(filterCmd)
        assertTrue(panel.isSelectionMode)
        assertEquals(listOf("part-1", "part-3", "part-4"), panel.visibleEntries.map { it.selectionId })

        // Caching and restoring preserves single-page selection mode even when source is not searchable.
        val cached = panel.toCachedState(fallbackSourceId = "", failure = null)
        assertTrue(cached != null)
        val restored = SearchPanelController()
        assertTrue(
            restored.restoreCachedState(
                cached = cached,
                selectableSourceIds = setOf("other-source"),
                fallbackSourceId = "other-source",
                visibleRows = 5,
                filter = { it },
            )
        )
        assertTrue(restored.isSelectionMode)
        assertEquals(4, restored.visibleEntries.size)
    }

    @Test
    fun `selection session chases deferred scroll offset across multiple pages without empty-refill cap`() {
        val panel = SearchPanelController(pageSize = 20, prefetchThreshold = 2, maxRemoteEmptyFilterRefills = 2)
        panel.openSelectionChoices(
            sessionId = "sess-big",
            entries = (1..20).map { entry("s-$it") },
            offset = 0,
            reportedTotal = 60,
            hasMore = true,
            visibleRows = 5,
            filter = { it },
        )

        val cmd1 = panel.scrollTo(
            targetOffset = 45,
            visibleRows = 5,
            fromDrag = true,
            canSearch = false,
            selectedSourceId = null,
        )
        val page1 = assertIs<SearchPageCommand.FetchSelectionPage>(cmd1)
        assertEquals("sess-big", page1.sessionId)
        assertEquals(20, page1.offset)
        panel.markRequestDispatched(page1, 100L)

        // Page 1 loads 20..39 -> loadedMaxOffset = 35 < 45 -> automatically chases page 2.
        val out1 = panel.onSelectionPageResponse(
            requestId = 100L,
            sessionId = "sess-big",
            entries = (21..40).map { entry("s-$it") },
            offset = 20,
            reportedTotal = 60,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            filter = { it },
        )
        val page2 = assertIs<SearchPageCommand.FetchSelectionPage>(out1.nextCommand)
        assertEquals(40, page2.offset)
        panel.markRequestDispatched(page2, 101L)

        // Page 2 loads 40..59 -> loadedMaxOffset = 55 >= 45 -> settles scrollOffset at 45.
        val out2 = panel.onSelectionPageResponse(
            requestId = 101L,
            sessionId = "sess-big",
            entries = (41..60).map { entry("s-$it") },
            offset = 40,
            reportedTotal = 60,
            hasMore = false,
            failure = null,
            visibleRows = 5,
            filter = { it },
        )
        assertTrue(out2.accepted)
        assertEquals(45, panel.scrollOffset)
        assertNull(out2.nextCommand)
    }

    @Test
    fun `dispatch failure resets loading and does not latch drag state`() {
        val panel = SearchPanelController(pageSize = 20, prefetchThreshold = 2)
        val req0 = panel.beginRemoteSearch("q", "bili")
        panel.markRequestDispatched(req0, null)
        assertFalse(panel.loading)

        // Populate page 0 and verify failed drag dispatch does not latch dragRequestedRemotePage.
        panel.markRequestDispatched(req0, 1L)
        panel.onRemoteSearchResponse(
            requestId = 1L,
            query = "q",
            sourceId = "bili",
            entries = (1..20).map { entry("e-$it") },
            offset = 0,
            reportedTotal = 60,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            filter = { it },
        )

        panel.onDragStarted()
        val cmd = assertIs<SearchPageCommand.FetchRemoteSearch>(
            panel.scrollTo(50, visibleRows = 5, fromDrag = true, canSearch = true, selectedSourceId = "bili")
        )
        panel.markRequestDispatched(cmd, null)
        assertFalse(panel.loading)

        // Retry within same drag is still allowed because the first send failed.
        val retryCmd = panel.scrollTo(55, visibleRows = 5, fromDrag = true, canSearch = true, selectedSourceId = "bili")
        assertIs<SearchPageCommand.FetchRemoteSearch>(retryCmd)
    }

    @Test
    fun `restoreCachedState skips unavailable remote source and does not auto refill`() {
        val panel = SearchPanelController()
        val cached = CachedSearchTabState(
            query = "abc",
            sourceId = "removed-source",
            entries = (1..5).map { entry("x-$it", "removed-source") },
            total = 20,
            hasMore = true,
        )
        assertFalse(
            panel.restoreCachedState(
                cached = cached,
                selectableSourceIds = setOf("bili"),
                fallbackSourceId = "bili",
                visibleRows = 5,
                filter = { it },
            )
        )
        assertEquals(SearchPanelMode.Idle, panel.mode)
    }

    @Test
    fun `beginRemoteSearch clears previous entries so failed page 0 cannot splice across queries`() {
        val panel = SearchPanelController(pageSize = 20, prefetchThreshold = 2)
        val appleReq = panel.beginRemoteSearch("apple", "bili")
        panel.markRequestDispatched(appleReq, 1L)
        panel.onRemoteSearchResponse(
            requestId = 1L,
            query = "apple",
            sourceId = "bili",
            entries = (1..20).map { entry("apple-$it") },
            offset = 0,
            reportedTotal = 100,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            filter = { it },
        )
        assertEquals(20, panel.rawEntries.size)

        // Start searching "banana", then fail dispatch / fail page 0.
        val bananaReq = panel.beginRemoteSearch("banana", "bili")
        assertEquals(emptyList(), panel.rawEntries)
        assertEquals(emptyList(), panel.visibleEntries)
        assertFalse(panel.hasMore)
        panel.markRequestDispatched(bananaReq, null)

        // Scrolling after failed search must NOT fetch offset=20 of "banana" onto old "apple" entries.
        assertNull(panel.scrollTo(20, visibleRows = 5, fromDrag = false, canSearch = true, selectedSourceId = "bili"))
        assertNull(panel.maybeLoadMore(visibleRows = 5, canSearch = true, selectedSourceId = "bili"))
    }

    @Test
    fun `drag latch blocks chained remote prefetch inside onRemoteSearchResponse while drag is active`() {
        val panel = SearchPanelController(pageSize = 20, prefetchThreshold = 2)
        val req0 = panel.beginRemoteSearch("filtered", "bili")
        panel.markRequestDispatched(req0, 1L)
        panel.onRemoteSearchResponse(
            requestId = 1L,
            query = "filtered",
            sourceId = "bili",
            entries = (1..20).map { entry("p0-$it") },
            offset = 0,
            reportedTotal = 100,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            filter = { list -> list.take(6) },
        )

        panel.onDragStarted()
        val dragCmd = assertIs<SearchPageCommand.FetchRemoteSearch>(
            panel.scrollTo(40, visibleRows = 5, fromDrag = true, canSearch = true, selectedSourceId = "bili")
        )
        panel.markRequestDispatched(dragCmd, 2L)

        // Page 1 returns 20 raw rows but only 1 passes filter (still within prefetch threshold):
        // because drag is still active and latched, response must NOT chain page 2 automatically.
        val out = panel.onRemoteSearchResponse(
            requestId = 2L,
            query = "filtered",
            sourceId = "bili",
            entries = (1..20).map { entry("p1-$it") },
            offset = 20,
            reportedTotal = 100,
            hasMore = true,
            failure = null,
            visibleRows = 5,
            canSearch = true,
            selectedSourceId = "bili",
            filter = { list -> list.filter { it.selectionId.endsWith("-1") } },
        )
        assertTrue(out.accepted)
        assertNull(out.nextCommand, "active drag latch must prevent chained remote prefetch on response")
    }

    @Test
    fun `failed selection page dispatch clears deferredScrollOffset`() {
        val panel = SearchPanelController(pageSize = 20, prefetchThreshold = 2)
        panel.openSelectionChoices(
            sessionId = "sess-fail",
            entries = (1..20).map { entry("s-$it") },
            offset = 0,
            reportedTotal = 60,
            hasMore = true,
            visibleRows = 5,
            filter = { it },
        )
        val cmd = assertIs<SearchPageCommand.FetchSelectionPage>(
            panel.scrollTo(45, visibleRows = 5, fromDrag = true, canSearch = false, selectedSourceId = null)
        )
        assertEquals(45, (panel.mode as SearchPanelMode.SelectionSession).deferredScrollOffset)
        panel.markRequestDispatched(cmd, null)
        assertFalse(panel.loading)
        assertNull((panel.mode as SearchPanelMode.SelectionSession).deferredScrollOffset)
    }

    @Test
    fun `RemoteSearchPaging shouldPrefetch supports both viewport and focus index`() {
        // Focus-driven (Terminal): 10 visible items, threshold 6, selected index 4 -> 4 >= 10 - 6 -> prefetch!
        assertTrue(
            RemoteSearchPaging.shouldPrefetch(
                visibleCount = 10,
                rawCount = 10,
                hasMore = true,
                cursorEndIndex = 4,
                prefetchThreshold = 6,
            )
        )
        assertFalse(
            RemoteSearchPaging.shouldPrefetch(
                visibleCount = 10,
                rawCount = 10,
                hasMore = true,
                cursorEndIndex = 3,
                prefetchThreshold = 6,
            )
        )
        // Filtered empty visible list with non-empty raw page triggers refill.
        assertTrue(
            RemoteSearchPaging.shouldPrefetch(
                visibleCount = 0,
                rawCount = 20,
                hasMore = true,
                cursorEndIndex = 0,
                prefetchThreshold = 2,
            )
        )
    }
}
