package org.lolicode.moemusic.core.network

import kotlinx.coroutines.CancellationException
import org.lolicode.moemusic.api.FilterBlockException
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.MoeMusicUser
import org.lolicode.moemusic.api.SearchableMusicSource
import org.lolicode.moemusic.api.model.*
import org.lolicode.moemusic.api.service.IdentifierSubmitOutcome
import org.lolicode.moemusic.api.service.PlaybackAction
import org.lolicode.moemusic.api.service.QueueClearOutcome
import org.lolicode.moemusic.api.service.QueueRemoveResult
import org.lolicode.moemusic.api.service.SelectionSubmitOutcome
import org.lolicode.moemusic.core.config.ModConfigManager
import org.lolicode.moemusic.core.contentfilter.ContentFilterRuleEditor
import org.lolicode.moemusic.core.error.UserFacingErrors
import org.lolicode.moemusic.core.i18n.Localization
import org.lolicode.moemusic.core.permission.PermissionNodes
import org.lolicode.moemusic.core.playback.TimeSyncHandler
import org.lolicode.moemusic.core.plugin.PluginManager
import org.lolicode.moemusic.core.protocol.MoeMusicProtocol
import org.lolicode.moemusic.core.protocol.PacketId
import org.lolicode.moemusic.core.protocol.PacketIds
import org.lolicode.moemusic.core.protocol.PacketRegistry
import org.lolicode.moemusic.core.protocol.ProtocolViewMapper
import org.lolicode.moemusic.core.protocol.proto.*
import org.lolicode.moemusic.core.runtime.ServerRuntimeCoordinator
import org.lolicode.moemusic.core.session.UserSessionRegistry
import org.lolicode.moemusic.core.source.SelectionSessionManager
import org.lolicode.moemusic.core.transport.FramedPayloadCodec
import org.lolicode.moemusic.core.transport.NetworkChannel
import org.lolicode.moemusic.core.user.UserActionServiceImpl
import org.slf4j.LoggerFactory
import java.util.UUID

interface ServerPacketSessionBridge {
    fun activate(sender: MoeMusicUser, locale: String, protocolVersion: Int): MoeMusicUser
    fun standby(sender: MoeMusicUser, locale: String, protocolVersion: Int): MoeMusicUser
    fun handleRegisteredClientLeave(userId: UUID)
    fun notifyOutdatedClient(user: MoeMusicUser, clientProtocolVersion: Int) {}
}

/**
 * Registers all inbound (C→S) packet handlers into [PacketRegistry].
 *
 * Each handler decodes the Wire proto and delegates to core services. Platform code only
 * supplies session bookkeeping through [ServerPacketSessionBridge] and the raw [NetworkChannel].
 */
class ServerPacketHandlers(
    private val channel: NetworkChannel,
    private val sessions: ServerPacketSessionBridge,
) {

    private data class QueueSlicePayload(
        val tracks: List<TrackInfoProto>,
        val failure: String?,
        val offset: Int = 0,
        val total: Int = tracks.size,
        val hasMore: Boolean = false,
    )

    private val logger = LoggerFactory.getLogger(ServerPacketHandlers::class.java)
    private val timeSyncHandler = TimeSyncHandler()

    fun registerAll(registry: PacketRegistry) {
        // CLIENT_HANDSHAKE — registers the user's locale plus initial playback participation.
        registry.register(
            PacketIds.CLIENT_HANDSHAKE,
            { ClientHandshake.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            val serverRecvMonotonic = System.nanoTime()
            if (sender == null) return@register
            if (msg.protocol_version !in MIN_SUPPORTED_PROTOCOL_VERSION..MoeMusicProtocol.VERSION) {
                val welcome = ServerWelcome(
                    accepted = false,
                    failure = "protocol_mismatch",
                    server_protocol_version = MoeMusicProtocol.VERSION,
                    initial_time_sync = buildSyncResponse(msg.client_send_monotonic, serverRecvMonotonic),
                    accepted_state = msg.initial_state,
                    reject_reason = ServerWelcomeRejectReason.SERVER_WELCOME_REJECT_PROTOCOL_MISMATCH,
                )
                sendToClient(sender, PacketIds.SERVER_WELCOME, welcome.encode())
                logger.warn(
                    "Rejected client handshake from {} (mod={}, protocol={} serverProtocol={})",
                    sender.displayName,
                    msg.mod_version,
                    msg.protocol_version,
                    MoeMusicProtocol.VERSION,
                )
                return@register
            }

            val normalizedLocale = Localization.normalizeLocale(msg.locale)
            val initialParticipation = msg.initial_state.toParticipation()
            val user = when (initialParticipation) {
                UserSessionRegistry.Participation.ACTIVE ->
                    sessions.activate(sender, normalizedLocale, msg.protocol_version)
                UserSessionRegistry.Participation.STANDBY ->
                    sessions.standby(sender, normalizedLocale, msg.protocol_version)
            }
            val searchService = PluginManager.searchService
            val sourceSnapshot = searchService.sourceSnapshot()
            logger.info(
                "Accepted client handshake from {} (locale={}, state={}, mod={}, protocol={}, sources={})",
                user.displayName,
                user.locale,
                initialParticipation,
                msg.mod_version,
                msg.protocol_version,
                sourceSnapshot.size,
            )
            if (msg.protocol_version < MoeMusicProtocol.VERSION) {
                logger.info(
                    "Client {} is running legacy protocol v{} (server protocol is v{}). Operating in backward-compatibility mode.",
                    user.displayName,
                    msg.protocol_version,
                    MoeMusicProtocol.VERSION,
                )
                sessions.notifyOutdatedClient(user, msg.protocol_version)
            }

            val sources = sourceSnapshot.map { source ->
                SearchSourceInfo(
                    id = source.id,
                    display_name = Localization.render(user.locale, source.displayName),
                    searchable = source is SearchableMusicSource,
                )
            }
            val defaultSourceId = searchService.defaultSearchSourceId()
            val initialTimeSync = buildSyncResponse(msg.client_send_monotonic, serverRecvMonotonic)
            val welcome = ServerWelcome(
                accepted = true,
                failure = "",
                server_protocol_version = MoeMusicProtocol.VERSION,
                initial_time_sync = initialTimeSync,
                accepted_state = msg.initial_state,
                sources = sources,
                default_source_id = defaultSourceId,
            )
            sendToClient(user, PacketIds.SERVER_WELCOME, welcome.encode())
            if (initialParticipation == UserSessionRegistry.Participation.ACTIVE) {
                // If the controller was auto-paused while no clients were connected, resume now.
                // This restores the exact position + restarts the advance timer for remaining time.
                ServerRuntimeCoordinator.ensureNativeAudienceLease()
                sendCatchUpSnapshot(user)
            }
        }

        registry.register(
            PacketIds.CLIENT_STATE_CHANGE,
            { ClientStateChange.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            when (msg.state.toParticipation()) {
                UserSessionRegistry.Participation.ACTIVE -> {
                    val locale = Localization.normalizeLocale(
                        UserSessionRegistry.localeFor(sender.id) ?: sender.locale
                    )
                    val protocolVersion = UserSessionRegistry.protocolVersion(sender.id)
                    val user = sessions.activate(sender, locale, protocolVersion)
                    logger.info("Client participation changed: {} -> ACTIVE", user.displayName)
                    ServerRuntimeCoordinator.ensureNativeAudienceLease()
                    sendCatchUpSnapshot(user)
                }

                UserSessionRegistry.Participation.STANDBY -> {
                    sessions.handleRegisteredClientLeave(sender.id)
                    logger.info("Client participation changed: {} -> STANDBY", sender.displayName)
                }
            }
        }

        // SYNC_REQUEST — respond with server-side timestamps via TimeSyncHandler
        registry.register(
            PacketIds.SYNC_REQUEST,
            { SyncRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            val response = timeSyncHandler.handleSyncRequest(msg)
            sendToClient(sender, PacketIds.SYNC_RESPONSE, response.encode())
            logger.debug("SyncRequest from {} → responded (clientSend={})", sender.displayName, msg.client_send_monotonic)
        }

        // UI_BOOTSTRAP_REQUEST — send the builtin GUI its initial queue snapshot plus UI capabilities
        registry.register(
            PacketIds.UI_BOOTSTRAP_REQUEST,
            { UiBootstrapRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            val response = try {
                ServerRuntimeCoordinator.rateLimitService.checkQueueRead(sender)
                val queuePayload = buildQueueSliceFor(sender, offset = 0, limit = msg.queue_limit)
                UiBootstrapResponse(
                    tracks = queuePayload.tracks,
                    failure = queuePayload.failure.orEmpty(),
                    capabilities = buildUiCapabilitiesFor(sender),
                    queue_offset = queuePayload.offset,
                    queue_total = queuePayload.total,
                    queue_has_more = queuePayload.hasMore,
                    request_id = msg.request_id,
                )
            } catch (e: Exception) {
                logHandledFailure("UiBootstrapRequest", sender, e)
                UiBootstrapResponse(
                    failure = render(sender, UserFacingErrors.classify(e)),
                    capabilities = buildUiCapabilitiesFor(sender),
                    request_id = msg.request_id,
                )
            }
            sendToClient(sender, PacketIds.UI_BOOTSTRAP_RESPONSE, response.encode())
            logger.debug(
                "UiBootstrapResponse → {}: {} tracks (offset={}, total={}, hasMore={}) failure='{}' hasSubmitDuplicatePermission={}",
                sender.displayName,
                response.tracks.size,
                response.queue_offset,
                response.queue_total,
                response.queue_has_more,
                response.failure,
                response.capabilities?.has_submit_duplicate_permission == true,
            )
        }

        // TRACK_SUBMIT — enqueue by (source_id, track_id); permission checks then authoritative lookup
        registry.register(
            PacketIds.TRACK_SUBMIT,
            { TrackSubmitRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            // Basic sanity check before any work
            if (msg.source_id.isBlank() || msg.track_id.isBlank()) {
                logger.warn(
                    "Rejected malformed TrackSubmit from {}: source={} id={} mode={}",
                    sender.displayName,
                    msg.source_id,
                    msg.track_id,
                    msg.mode,
                )
                sendToClient(
                    sender,
                    PacketIds.TRACK_SUBMIT_RESPONSE,
                    TrackSubmitResponse(
                        failure = render(sender, LocalizedText.key("error.moemusic.track.bad_request")),
                        request_id = msg.request_id,
                    ).encode(),
                )
                return@register
            }
            val mode = msg.mode.toTrackAddMode()
            logger.debug("TrackSubmit from {}: source={}, id={}", sender.displayName, msg.source_id, msg.track_id)
            ServerRuntimeCoordinator.launchServerSessionTask {
                val response = try {
                    val outcome = ServerRuntimeCoordinator.userActionService.submitBySourceAndId(
                        sourceId = msg.source_id,
                        trackId = msg.track_id,
                        submitter = sender,
                        mode = mode,
                    )
                    TrackSubmitResponse(
                        track_id = outcome.track.id,
                        track_title = outcome.track.title,
                        success = render(sender, successMessage(outcome.track, outcome.result)),
                        request_id = msg.request_id,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logHandledFailure("TrackSubmit", sender, e)
                    TrackSubmitResponse(
                        failure = render(sender, classifyForSender(sender, e)),
                        track_id = msg.track_id,
                        request_id = msg.request_id,
                    )
                }
                sendToClient(sender, PacketIds.TRACK_SUBMIT_RESPONSE, response.encode())
                if (response.failure.isBlank()) {
                    logger.debug(
                        "Track submit accepted from {}: source={} id={} title='{}' mode={} resultMessage='{}'",
                        sender.displayName,
                        msg.source_id,
                        response.track_id,
                        response.track_title,
                        mode,
                        response.success,
                    )
                } else {
                    logger.debug(
                        "Track submit rejected for {}: source={} id={} mode={} reason='{}'",
                        sender.displayName,
                        msg.source_id,
                        msg.track_id,
                        mode,
                        response.failure,
                    )
                }
            }
        }

        registry.register(
            PacketIds.SELECTION_SUBMIT,
            { SelectionSubmitRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            if (msg.source_id.isBlank() || msg.selection_id.isBlank()) {
                logger.debug(
                    "Rejected malformed SelectionSubmit from {}: source={} selection={} mode={}",
                    sender.displayName,
                    msg.source_id,
                    msg.selection_id,
                    msg.mode,
                )
                sendToClient(
                    sender,
                    PacketIds.SELECTION_SUBMIT_RESPONSE,
                    SelectionSubmitResponse(
                        failure = render(sender, LocalizedText.key("error.moemusic.selection.bad_request")),
                        request_id = msg.request_id,
                    ).encode(),
                )
                return@register
            }

            val mode = msg.mode.toTrackAddMode()
            ServerRuntimeCoordinator.launchServerSessionTask {
                val response = try {
                    val canBypass = senderHasFilterBypass(sender)
                    val canSeeDetail = senderHasFilterManage(sender)
                    when (val outcome = ServerRuntimeCoordinator.userActionService.submitBySelection(
                        sourceId = msg.source_id,
                        selectionId = msg.selection_id,
                        submitter = sender,
                        mode = mode,
                    )) {
                        is SelectionSubmitOutcome.Submitted -> SelectionSubmitResponse(
                            track_id = outcome.track.id,
                            track_title = outcome.track.title,
                            success = render(sender, successMessage(outcome.track, outcome.result)),
                            request_id = msg.request_id,
                        )

                        is SelectionSubmitOutcome.Choices -> {
                            val isV2 = org.lolicode.moemusic.core.session.UserSessionRegistry.protocolVersion(sender.id) < 3
                            if (isV2) {
                                SelectionSubmitResponse(
                                    success = render(sender, selectionPrompt()),
                                    choices = outcome.entries.map { entry ->
                                        ProtocolViewMapper.selectionToClientProto(entry, canBypass, canSeeDetail) { render(sender, it) }
                                    },
                                    offset = 0,
                                    total = outcome.entries.size,
                                    has_more = false,
                                    session_id = "",
                                    request_id = msg.request_id,
                                )
                            } else {
                                val session = SelectionSessionManager.createSession(
                                    ownerUserId = sender.id,
                                    sourceId = msg.source_id,
                                    entries = outcome.entries,
                                )
                                val page = SelectionSessionManager.getPage(
                                    sessionId = session.id,
                                    offset = 0,
                                    limit = 20,
                                    requesterId = sender.id,
                                )
                                SelectionSubmitResponse(
                                    success = render(sender, selectionPrompt()),
                                    choices = (page?.entries ?: outcome.entries).map { entry ->
                                        ProtocolViewMapper.selectionToClientProto(entry, canBypass, canSeeDetail) { render(sender, it) }
                                    },
                                    offset = page?.offset ?: 0,
                                    total = page?.total ?: outcome.entries.size,
                                    has_more = page?.hasMore ?: false,
                                    session_id = session.id,
                                    request_id = msg.request_id,
                                )
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logHandledFailure("SelectionSubmit", sender, e)
                    SelectionSubmitResponse(
                        failure = render(sender, classifyForSender(sender, e)),
                        request_id = msg.request_id,
                    )
                }
                sendToClient(sender, PacketIds.SELECTION_SUBMIT_RESPONSE, response.encode())
                when {
                    response.failure.isNotBlank() -> logger.debug(
                        "Selection submit rejected for {}: source={} selection={} mode={} reason='{}'",
                        sender.displayName,
                        msg.source_id,
                        msg.selection_id,
                        mode,
                        response.failure,
                    )
                    response.choices.isNotEmpty() -> logger.debug(
                        "Selection submit from {} returned {} choice(s): source={} selection={} mode={} (session={}, total={}, hasMore={})",
                        sender.displayName,
                        response.choices.size,
                        msg.source_id,
                        msg.selection_id,
                        mode,
                        response.session_id,
                        response.total,
                        response.has_more,
                    )
                    else -> logger.debug(
                        "Selection submit accepted from {}: source={} selection={} trackId={} title='{}' mode={} resultMessage='{}'",
                        sender.displayName,
                        msg.source_id,
                        msg.selection_id,
                        response.track_id,
                        response.track_title,
                        mode,
                        response.success,
                    )
                }
            }
        }

        registry.register(
            PacketIds.IDENTIFIER_SUBMIT,
            { IdentifierSubmitRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            val mode = msg.mode.toTrackAddMode()
            ServerRuntimeCoordinator.launchServerSessionTask {
                val response = try {
                    val canBypass = senderHasFilterBypass(sender)
                    val canSeeDetail = senderHasFilterManage(sender)
                    when (val outcome = ServerRuntimeCoordinator.userActionService.submitIdentifier(
                        identifier = msg.identifier,
                        submitter = sender,
                        mode = mode,
                    )) {
                        is IdentifierSubmitOutcome.Submitted -> IdentifierSubmitResponse(
                            track_id = outcome.track.id,
                            track_title = outcome.track.title,
                            success = render(sender, successMessage(outcome.track, outcome.result)),
                            request_id = msg.request_id,
                        )

                        is IdentifierSubmitOutcome.Choices -> {
                            val isV2 = org.lolicode.moemusic.core.session.UserSessionRegistry.protocolVersion(sender.id) < 3
                            if (isV2) {
                                IdentifierSubmitResponse(
                                    success = render(sender, selectionPrompt()),
                                    choices = outcome.entries.map { entry ->
                                        ProtocolViewMapper.selectionToClientProto(entry, canBypass, canSeeDetail) { render(sender, it) }
                                    },
                                    offset = 0,
                                    total = outcome.entries.size,
                                    has_more = false,
                                    session_id = "",
                                    request_id = msg.request_id,
                                )
                            } else {
                                val session = SelectionSessionManager.createSession(
                                    ownerUserId = sender.id,
                                    sourceId = outcome.entries.firstOrNull()?.sourceId.orEmpty(),
                                    entries = outcome.entries,
                                )
                                val page = SelectionSessionManager.getPage(
                                    sessionId = session.id,
                                    offset = 0,
                                    limit = 20,
                                    requesterId = sender.id,
                                )
                                IdentifierSubmitResponse(
                                    success = render(sender, selectionPrompt()),
                                    choices = (page?.entries ?: outcome.entries).map { entry ->
                                        ProtocolViewMapper.selectionToClientProto(entry, canBypass, canSeeDetail) { render(sender, it) }
                                    },
                                    offset = page?.offset ?: 0,
                                    total = page?.total ?: outcome.entries.size,
                                    has_more = page?.hasMore ?: false,
                                    session_id = session.id,
                                    request_id = msg.request_id,
                                )
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logHandledFailure("IdentifierSubmit", sender, e)
                    IdentifierSubmitResponse(
                        failure = render(sender, classifyForSender(sender, e)),
                        request_id = msg.request_id,
                    )
                }
                sendToClient(sender, PacketIds.IDENTIFIER_SUBMIT_RESPONSE, response.encode())
                logger.debug("IdentifierSubmit from {} handled for identifier='{}'", sender.displayName, msg.identifier)
                when {
                    response.failure.isNotBlank() -> logger.debug(
                        "Identifier submit rejected for {}: mode={} reason='{}'",
                        sender.displayName,
                        mode,
                        response.failure,
                    )
                    response.choices.isNotEmpty() -> logger.debug(
                        "Identifier submit from {} returned {} choice(s): mode={}",
                        sender.displayName,
                        response.choices.size,
                        mode,
                    )
                    else -> logger.debug(
                        "Identifier submit accepted from {}: trackId={} title='{}' mode={} resultMessage='{}'",
                        sender.displayName,
                        response.track_id,
                        response.track_title,
                        mode,
                        response.success,
                    )
                }
            }
        }

        // SEARCH_REQUEST — run search via SearchService and respond to the requesting client only
        registry.register(
            PacketIds.SEARCH_REQUEST,
            { SearchRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            val effectiveLimit = if (msg.limit > 0) msg.limit else 20
            val query = SearchQuery(
                query = msg.query,
                sourceId = msg.source_id.ifEmpty { null },
                limit = effectiveLimit,
                offset = msg.offset,
            )
            logger.debug("SearchRequest from {}: query='{}' limit={} offset={}", sender.displayName, query.query, query.limit, query.offset)
            ServerRuntimeCoordinator.launchServerSessionTask {
                val response = try {
                    val outcome = ServerRuntimeCoordinator.userActionService.search(query, sender)
                    val canBypass = senderHasFilterBypass(sender)
                    val canSeeDetail = senderHasFilterManage(sender)
                    SearchResponse(
                        entries = outcome.entries.map { entry ->
                            ProtocolViewMapper.selectionToClientProto(entry, canBypass, canSeeDetail) { render(sender, it) }
                        },
                        source_id = outcome.sourceId,
                        query = msg.query,
                        offset = msg.offset,
                        total = outcome.total,
                        failure = outcome.failure?.let { render(sender, it) }.orEmpty(),
                        has_more = outcome.hasMore,
                        request_id = msg.request_id,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logHandledFailure("SearchRequest", sender, e)
                    SearchResponse(
                        source_id = msg.source_id,
                        query = msg.query,
                        offset = msg.offset,
                        failure = render(sender, classifyForSender(sender, e)),
                        has_more = false,
                        request_id = msg.request_id,
                    )
                }
                sendToClient(sender, PacketIds.SEARCH_RESPONSE, response.encode())
                logger.debug("SearchResponse → {}: {} results failure='{}'", sender.displayName, response.entries.size, response.failure)
            }
        }

        // QUEUE_REQUEST — send the current user queue to the requesting client
        registry.register(
            PacketIds.QUEUE_REQUEST,
            { QueueRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            val response = try {
                ServerRuntimeCoordinator.rateLimitService.checkQueueRead(sender)
                val queuePayload = buildQueueSliceFor(sender, offset = msg.offset, limit = msg.limit)
                QueueResponse(
                    tracks = queuePayload.tracks,
                    failure = queuePayload.failure.orEmpty(),
                    offset = queuePayload.offset,
                    total = queuePayload.total,
                    has_more = queuePayload.hasMore,
                    request_id = msg.request_id,
                )
            } catch (e: Exception) {
                logHandledFailure("QueueRequest", sender, e)
                QueueResponse(
                    failure = render(sender, UserFacingErrors.classify(e)),
                    request_id = msg.request_id,
                )
            }
            sendToClient(sender, PacketIds.QUEUE_RESPONSE, response.encode())
            logger.debug(
                "QueueResponse → {}: {} tracks (offset={}, total={}, hasMore={}) failure='{}'",
                sender.displayName,
                response.tracks.size,
                response.offset,
                response.total,
                response.has_more,
                response.failure,
            )
        }

        // SELECTION_PAGE_REQUEST — fetch subsequent pages of choices from an active selection session
        registry.register(
            PacketIds.SELECTION_PAGE_REQUEST,
            { SelectionPageRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            val response = try {
                ServerRuntimeCoordinator.rateLimitService.checkSelection(sender)
                val bypassOwnership = hasPermission(sender, PermissionNodes.QUEUE_CONTROL)
                val page = SelectionSessionManager.getPage(
                    sessionId = msg.session_id,
                    offset = msg.offset,
                    limit = msg.limit,
                    requesterId = sender.id,
                    bypassOwnership = bypassOwnership,
                )
                if (page == null) {
                    SelectionPageResponse(
                        session_id = msg.session_id,
                        failure = render(sender, LocalizedText.key("error.moemusic.selection.session_expired")),
                        request_id = msg.request_id,
                    )
                } else {
                    val canBypass = senderHasFilterBypass(sender)
                    val canSeeDetail = senderHasFilterManage(sender)
                    SelectionPageResponse(
                        session_id = page.sessionId,
                        choices = page.entries.map { entry ->
                            ProtocolViewMapper.selectionToClientProto(entry, canBypass, canSeeDetail) { render(sender, it) }
                        },
                        offset = page.offset,
                        total = page.total,
                        has_more = page.hasMore,
                        request_id = msg.request_id,
                    )
                }
            } catch (e: Exception) {
                logHandledFailure("SelectionPageRequest", sender, e)
                SelectionPageResponse(
                    session_id = msg.session_id,
                    failure = render(sender, classifyForSender(sender, e)),
                    request_id = msg.request_id,
                )
            }
            sendToClient(sender, PacketIds.SELECTION_PAGE_RESPONSE, response.encode())
            logger.debug(
                "SelectionPageResponse → {}: session={} {} choices (offset={}, total={}, hasMore={}) failure='{}'",
                sender.displayName,
                response.session_id,
                response.choices.size,
                response.offset,
                response.total,
                response.has_more,
                response.failure,
            )
        }

        // QUEUE_REMOVE_REQUEST — remove a track from the user queue by (source_id, track_id) or queue_entry_id
        registry.register(
            PacketIds.QUEUE_REMOVE_REQUEST,
            { QueueRemoveRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            val response = try {
                val removal = if (msg.queue_entry_id.isBlank()) {
                    ServerRuntimeCoordinator.userActionService.removeQueuedTrack(
                        sourceId = msg.source_id,
                        trackId = msg.track_id,
                        requester = sender,
                    )
                } else {
                    ServerRuntimeCoordinator.userActionService.removeQueuedTrackByEntryId(
                        sourceId = msg.source_id,
                        trackId = msg.track_id,
                        queueEntryId = msg.queue_entry_id,
                        requester = sender,
                    )
                }
                when (removal.result) {
                    QueueRemoveResult.REMOVED -> QueueRemoveResponse(request_id = msg.request_id)
                    QueueRemoveResult.NOT_FOUND ->
                        QueueRemoveResponse(
                            failure = render(sender, LocalizedText.key("error.moemusic.queue.track_not_found")),
                            request_id = msg.request_id,
                        )
                    QueueRemoveResult.FORBIDDEN ->
                        QueueRemoveResponse(
                            failure = render(sender, LocalizedText.key("error.moemusic.queue.remove_forbidden")),
                            request_id = msg.request_id,
                        )
                    else ->
                        QueueRemoveResponse(
                            failure = render(sender, LocalizedText.key("error.moemusic.internal")),
                            request_id = msg.request_id,
                        )
                }
            } catch (e: Exception) {
                logHandledFailure("QueueRemoveRequest", sender, e)
                QueueRemoveResponse(
                    failure = render(sender, UserFacingErrors.classify(e)),
                    request_id = msg.request_id,
                )
            }
            sendToClient(sender, PacketIds.QUEUE_REMOVE_RESPONSE, response.encode())
            logger.debug(
                "Queue remove from {}: source={} trackId={} result={}",
                sender.displayName,
                msg.source_id,
                msg.track_id,
                if (response.failure.isBlank()) "REMOVED" else "REJECTED '${response.failure}'",
            )
        }

        // QUEUE_CLEAR_REQUEST — clear tracks from user queue via packet (GUI-driven)
        registry.register(
            PacketIds.QUEUE_CLEAR_REQUEST,
            { QueueClearRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            val response = try {
                val outcome = when (msg.scope) {
                    QueueClearScopeProto.QUEUE_CLEAR_SCOPE_ALL -> {
                        ServerRuntimeCoordinator.userActionService.clearQueue(
                            targetUserId = null,
                            targetUserName = null,
                            requester = sender,
                        )
                    }
                    QueueClearScopeProto.QUEUE_CLEAR_SCOPE_SELF -> {
                        ServerRuntimeCoordinator.userActionService.clearQueue(
                            targetUserId = sender.id,
                            targetUserName = null,
                            requester = sender,
                        )
                    }
                    QueueClearScopeProto.QUEUE_CLEAR_SCOPE_USER -> {
                        val trimmedTarget = msg.target_user_id.trim()
                        if (trimmedTarget.isBlank()) {
                            QueueClearOutcome(0, LocalizedText.key("error.moemusic.queue.clear_invalid_target"))
                        } else {
                            val targetUuid = runCatching { UUID.fromString(trimmedTarget) }.getOrNull()
                            val targetName = if (targetUuid == null) trimmedTarget else null
                            ServerRuntimeCoordinator.userActionService.clearQueue(
                                targetUserId = targetUuid,
                                targetUserName = targetName,
                                requester = sender,
                            )
                        }
                    }
                    else -> {
                        QueueClearOutcome(0, LocalizedText.key("error.moemusic.queue.clear_invalid_target"))
                    }
                }
                val failure = outcome.failure?.let { render(sender, it) }.orEmpty()
                val success = if (failure.isBlank()) {
                    if (outcome.removedCount == 0) {
                        render(sender, LocalizedText.key("action.moemusic.queue.cleared_none"))
                    } else {
                        when (msg.scope) {
                            QueueClearScopeProto.QUEUE_CLEAR_SCOPE_ALL ->
                                render(sender, LocalizedText.key("action.moemusic.queue.cleared_all", outcome.removedCount.toString()))
                            QueueClearScopeProto.QUEUE_CLEAR_SCOPE_SELF ->
                                render(sender, LocalizedText.key("action.moemusic.queue.cleared_self", outcome.removedCount.toString()))
                            QueueClearScopeProto.QUEUE_CLEAR_SCOPE_USER ->
                                render(sender, LocalizedText.key("action.moemusic.queue.cleared_user", outcome.removedCount.toString(), msg.target_user_id.trim()))
                            else -> ""
                        }
                    }
                } else ""
                QueueClearResponse(
                    request_id = msg.request_id,
                    removed_count = outcome.removedCount,
                    failure = failure,
                    success = success,
                )
            } catch (e: Exception) {
                logHandledFailure("QueueClearRequest", sender, e)
                QueueClearResponse(
                    failure = render(sender, UserFacingErrors.classify(e)),
                    request_id = msg.request_id,
                )
            }
            sendToClient(sender, PacketIds.QUEUE_CLEAR_RESPONSE, response.encode())
            logger.debug(
                "Queue clear from {}: scope={} target={} removedCount={} result={}",
                sender.displayName,
                msg.scope,
                msg.target_user_id,
                response.removed_count,
                if (response.failure.isBlank()) "SUCCESS" else "REJECTED '${response.failure}'",
            )
        }

        // PLAYBACK_CONTROL_REQUEST — pause/resume/skip/stop/seek via packet (GUI-driven)
        registry.register(
            PacketIds.PLAYBACK_CONTROL_REQUEST,
            { PlaybackControlRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            val action = msg.action.toApi()
            val needsAsyncRefresh = (action == PlaybackAction.RESUME || action == PlaybackAction.SEEK) &&
                ServerRuntimeCoordinator.serverRuntimeInitialized &&
                ServerRuntimeCoordinator.playbackController.needsPlaybackRefreshNow(
                    allowWhenPaused = action == PlaybackAction.RESUME,
                )
            val sendResponse: (PlaybackControlResponse) -> Unit = { response ->
                sendToClient(sender, PacketIds.PLAYBACK_CONTROL_RESPONSE, response.encode())
                logger.debug(
                    "Playback control from {}: action={} posMs={} result={}",
                    sender.displayName,
                    msg.action,
                    msg.position_ms,
                    when {
                        response.failure.isNotBlank() -> "REJECTED '${response.failure}'"
                        response.success.isNotBlank() -> "OK '${response.success}'"
                        else -> "OK"
                    },
                )
            }
            if (needsAsyncRefresh) {
                ServerRuntimeCoordinator.launchServerSessionTask {
                    val response = try {
                        val service = ServerRuntimeCoordinator.userActionService
                        val outcome = if (service is UserActionServiceImpl) {
                            service.controlPlaybackAsync(
                                action = action,
                                requester = sender,
                                positionMs = msg.position_ms,
                            )
                        } else {
                            service.controlPlayback(
                                action = action,
                                requester = sender,
                                positionMs = msg.position_ms,
                            )
                        }
                        PlaybackControlResponse(
                            failure = outcome.failure?.let { render(sender, it) }.orEmpty(),
                            success = outcome.success?.let { render(sender, it) }.orEmpty(),
                            request_id = msg.request_id,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logHandledFailure("PlaybackControlRequest", sender, e)
                        PlaybackControlResponse(
                            failure = render(sender, UserFacingErrors.classify(e)),
                            request_id = msg.request_id,
                        )
                    }
                    sendResponse(response)
                }
            } else {
                val response = try {
                    val outcome = ServerRuntimeCoordinator.userActionService.controlPlayback(
                        action = action,
                        requester = sender,
                        positionMs = msg.position_ms,
                    )
                    PlaybackControlResponse(
                        failure = outcome.failure?.let { render(sender, it) }.orEmpty(),
                        success = outcome.success?.let { render(sender, it) }.orEmpty(),
                        request_id = msg.request_id,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logHandledFailure("PlaybackControlRequest", sender, e)
                    PlaybackControlResponse(
                        failure = render(sender, UserFacingErrors.classify(e)),
                        request_id = msg.request_id,
                    )
                }
                sendResponse(response)
            }
        }

        registry.register(
            PacketIds.CONTENT_FILTER_ACTION_REQUEST,
            { ContentFilterActionRequest.ADAPTER.decode(FramedPayloadCodec.unwrapServerInbound(it)) },
        ) { msg, sender ->
            if (sender == null) return@register
            if (!hasPermission(sender, PermissionNodes.CONTENT_FILTER_MANAGE)) {
                logger.debug(
                    "Rejected content filter action from {} without permission {}: action={} target={} source={} value={}",
                    sender.displayName,
                    PermissionNodes.CONTENT_FILTER_MANAGE.id,
                    msg.action,
                    msg.target,
                    msg.source_id,
                    msg.value_id,
                )
                sendToClient(
                    sender,
                    PacketIds.CONTENT_FILTER_ACTION_RESPONSE,
                    ContentFilterActionResponse(
                        failure = render(sender, PermissionNodes.CONTENT_FILTER_MANAGE.deniedMessage),
                        target = msg.target,
                        source_id = msg.source_id,
                        value_id = msg.value_id,
                        request_id = msg.request_id,
                    ).encode(),
                )
                return@register
            }

            val sourceId = msg.source_id.trim()
            val valueId = msg.value_id.trim()
            val note = msg.note.trim().ifEmpty { null }
            if (sourceId.isBlank() || valueId.isBlank()) {
                logger.debug(
                    "Rejected malformed content filter action from {}: action={} target={} source={} value={}",
                    sender.displayName,
                    msg.action,
                    msg.target,
                    sourceId,
                    valueId,
                )
                sendToClient(
                    sender,
                    PacketIds.CONTENT_FILTER_ACTION_RESPONSE,
                    ContentFilterActionResponse(
                        failure = render(sender, LocalizedText.key("error.moemusic.track.bad_request")),
                        target = msg.target,
                        source_id = sourceId,
                        value_id = valueId,
                        request_id = msg.request_id,
                    ).encode(),
                )
                return@register
            }

            val action = when (msg.action) {
                ContentFilterActionProto.CONTENT_FILTER_ACTION_BAN -> ContentFilterRuleAction.BAN
                ContentFilterActionProto.CONTENT_FILTER_ACTION_UNBAN -> ContentFilterRuleAction.UNBAN
            }
            val response = try {
                when (msg.target) {
                    ContentFilterTargetProto.CONTENT_FILTER_TARGET_TRACK -> {
                        val result = ContentFilterRuleEditor.updateTrackRule(sourceId, valueId, action, note)
                        if (result.nowBlocked) {
                            val removal = ServerRuntimeCoordinator.playbackController.removeQueuedTrack(
                                sourceId = sourceId,
                                trackId = valueId,
                                requester = null,
                                bypassOwnership = true,
                            )
                            if (removal == QueueRemoveResult.NOT_FOUND) {
                                ServerRuntimeCoordinator.playbackController.skipIfCurrentTrackMatches(sourceId, valueId)
                            }
                        }
                        ContentFilterActionResponse(
                            success = render(sender, trackFilterMessage(action, result.nowBlocked, valueId, result.changed)),
                            target = msg.target,
                            source_id = sourceId,
                            value_id = valueId,
                            blocked_now = result.nowBlocked,
                            request_id = msg.request_id,
                        )
                    }

                    ContentFilterTargetProto.CONTENT_FILTER_TARGET_ARTIST -> {
                        val result = ContentFilterRuleEditor.updateArtistRules(sourceId, listOf(valueId), action, note)
                        ContentFilterActionResponse(
                            success = render(sender, artistFilterMessage(action, result.nowBlocked, valueId, result.changed)),
                            target = msg.target,
                            source_id = sourceId,
                            value_id = valueId,
                            blocked_now = result.nowBlocked,
                            request_id = msg.request_id,
                        )
                    }
                }
            } catch (e: Exception) {
                logHandledFailure("ContentFilterActionRequest", sender, e)
                ContentFilterActionResponse(
                    failure = render(sender, UserFacingErrors.classify(e)),
                    target = msg.target,
                    source_id = sourceId,
                    value_id = valueId,
                    request_id = msg.request_id,
                )
            }
            sendToClient(sender, PacketIds.CONTENT_FILTER_ACTION_RESPONSE, response.encode())
            logger.info(
                "Content filter action from {}: action={} target={} source={} value={} result={}",
                sender.displayName,
                action,
                msg.target,
                sourceId,
                valueId,
                if (response.failure.isBlank()) "OK blockedNow=${response.blocked_now}" else "REJECTED '${response.failure}'",
            )
        }
    }

    private fun sendCatchUpSnapshot(user: MoeMusicUser) {
        if (!ServerRuntimeCoordinator.serverRuntimeInitialized) return
        val controller = ServerRuntimeCoordinator.playbackController
        if (!controller.needsPlaybackRefreshNow()) {
            controller.publishCatchUpSnapshot { snapshot ->
                if (UserSessionRegistry.getActive(user.id) != null) {
                    sendCatchUpSnapshotPayload(user, snapshot)
                }
            }
            return
        }
        ServerRuntimeCoordinator.launchServerSessionTask {
            controller.publishCatchUpSnapshotAsync { snapshot ->
                if (UserSessionRegistry.getActive(user.id) != null) {
                    sendCatchUpSnapshotPayload(user, snapshot)
                }
            }
        }
    }

    private fun sendCatchUpSnapshotPayload(user: MoeMusicUser, snapshot: PlaybackSnapshot) {
        sendToClient(
            user,
            PacketIds.PLAYBACK_SNAPSHOT_PUSH,
            PlaybackSnapshotPush(
                snapshot = snapshot,
                reason = PlaybackSnapshotPushReason.PLAYBACK_SNAPSHOT_PUSH_REASON_CATCH_UP,
            ).encode(),
        )
    }

    private fun sendToClient(user: MoeMusicUser, packetId: PacketId, payload: ByteArray) {
        try {
            this.channel.sendToClient(user, packetId, payload)
        } catch (e: Exception) {
            logger.error("Failed to send packet {} to {}: {}", packetId, user.displayName, e.message, e)
        }
    }

    private fun hasPermission(sender: MoeMusicUser, permission: PermissionNodes.Node): Boolean {
        return sender.hasPermission(permission.id, permission.defaultLevel())
    }

    private fun buildUiCapabilitiesFor(sender: MoeMusicUser): UiCapabilitySnapshot =
        UiCapabilitySnapshot(
            has_search_permission = hasPermission(sender, PermissionNodes.SEARCH),
            has_queue_view_permission = hasPermission(sender, PermissionNodes.QUEUE_VIEW),
            has_submit_permission = hasPermission(sender, PermissionNodes.SUBMIT),
            has_submit_skip_autoplay_permission = hasPermission(sender, PermissionNodes.SUBMIT_SKIP_AUTOPLAY),
            has_queue_control_permission = hasPermission(sender, PermissionNodes.QUEUE_CONTROL),
            has_vote_permission = hasPermission(sender, PermissionNodes.VOTE),
            has_playback_control_permission = hasPermission(sender, PermissionNodes.PLAYBACK_CONTROL),
            has_content_filter_manage_permission = hasPermission(sender, PermissionNodes.CONTENT_FILTER_MANAGE),
            has_submit_duplicate_permission = hasPermission(sender, PermissionNodes.SUBMIT_DUPLICATE),
        )

    private fun buildQueueSliceFor(
        sender: MoeMusicUser,
        offset: Int = 0,
        limit: Int = 0,
    ): QueueSlicePayload {
        if (!hasPermission(sender, PermissionNodes.QUEUE_VIEW)) {
            return QueueSlicePayload(
                tracks = emptyList(),
                failure = render(sender, PermissionNodes.QUEUE_VIEW.deniedMessage),
                offset = 0,
                total = 0,
                hasMore = false,
            )
        }
        val protocolVersion = org.lolicode.moemusic.core.session.UserSessionRegistry.protocolVersion(sender.id)
        val isV2 = protocolVersion < 3

        val configuredMax = ModConfigManager.config.media.maxQueueResultsPerPage
        
        val effectiveLimit = if (isV2) {
            configuredMax.coerceAtMost(100)
        } else {
            (if (limit > 0) limit else 20).coerceIn(1, configuredMax)
        }
        
        val sliceResult = ServerRuntimeCoordinator.queue.userQueueSliceWithTotal(
            offset = if (isV2) 0 else offset, 
            limit = effectiveLimit
        )
        val total = sliceResult.totalSize
        val snapshot = sliceResult.tracks
        
        val canBypass = senderHasFilterBypass(sender)
        val canSeeDetail = senderHasFilterManage(sender)
        
        val normalizedOffset = if (isV2) 0 else offset.coerceIn(0, total)
        val toIndex = (normalizedOffset + snapshot.size)
        val hasMore = if (isV2) false else toIndex < total

        return QueueSlicePayload(
            tracks = snapshot.map { track ->
                ProtocolViewMapper.trackToClientProto(track, canBypass, canSeeDetail) { render(sender, it) }
            },
            failure = null,
            offset = normalizedOffset,
            total = total,
            hasMore = hasMore,
        )
    }

    private fun render(sender: MoeMusicUser, text: LocalizedText): String =
        Localization.render(sender.locale, text)

    private fun successMessage(track: TrackInfo, result: TrackAddResult): LocalizedText {
        val title = track.title.ifBlank { track.id.ifBlank { "track" } }
        return LocalizedText.key("action.moemusic.track.queued", title)
    }

    private fun selectionPrompt(): LocalizedText =
        LocalizedText.key("action.moemusic.selection.choose_prompt")

    private fun trackFilterMessage(
        action: ContentFilterRuleAction,
        nowBlocked: Boolean,
        label: String,
        changed: Boolean,
    ): LocalizedText = when {
        nowBlocked && changed -> LocalizedText.key("action.moemusic.filter.track_banned", label)
        nowBlocked -> LocalizedText.key("action.moemusic.filter.track_already_banned", label)
        action == ContentFilterRuleAction.TOGGLE || changed -> LocalizedText.key("action.moemusic.filter.track_unbanned", label)
        else -> LocalizedText.key("action.moemusic.filter.track_already_unbanned", label)
    }

    private fun artistFilterMessage(
        action: ContentFilterRuleAction,
        nowBlocked: Boolean,
        label: String,
        changed: Boolean,
    ): LocalizedText = when {
        nowBlocked && changed -> LocalizedText.key("action.moemusic.filter.artist_banned", label)
        nowBlocked -> LocalizedText.key("action.moemusic.filter.artist_already_banned", label)
        action == ContentFilterRuleAction.TOGGLE || changed -> LocalizedText.key("action.moemusic.filter.artist_unbanned", label)
        else -> LocalizedText.key("action.moemusic.filter.artist_already_unbanned", label)
    }

    /**
     * Classify an exception for packet output, applying filter-detail masking.
     *
     * [FilterBlockException] reveals the full rejection reason only to [senderHasFilterManage]
     * users; everyone else receives the generic managed message.
     */
    private fun classifyForSender(sender: MoeMusicUser, e: Exception): LocalizedText =
        if (e is FilterBlockException && !senderHasFilterManage(sender)) e.maskedReason
        else UserFacingErrors.classify(e)

    private fun logHandledFailure(action: String, sender: MoeMusicUser, error: Exception) {
        if (UserFacingErrors.isExpected(error)) {
            logger.debug("{} rejected for {}: {}", action, sender.displayName, error.message)
        } else {
            logger.error("{} failed for {}: {}", action, sender.displayName, error.message, error)
        }
    }

    /**
     * Whether [sender] holds the filter bypass privilege (`moemusic.privilege.bypass.filter`).
     *
     * When true, filter-blocked tracks appear as available to this sender (no `unavailable_reason`
     * is set for filter hits). The submission gate still enforces bypass at enqueue time.
     */
    private fun senderHasFilterBypass(sender: MoeMusicUser): Boolean =
        sender.hasPermission(PermissionNodes.CONTENT_FILTER_BYPASS.id, PermissionNodes.CONTENT_FILTER_BYPASS.defaultLevel())

    /**
     * Whether [sender] holds the content-filter manage privilege.
     *
     * When true the full filter-rule detail (e.g. matched pattern) is shown in search and queue
     * responses. When false, filtered items display a generic "managed by server policy" message.
     */
    private fun senderHasFilterManage(sender: MoeMusicUser): Boolean =
        sender.hasPermission(PermissionNodes.CONTENT_FILTER_MANAGE.id, PermissionNodes.CONTENT_FILTER_MANAGE.defaultLevel())

    private fun ClientStateProto.toParticipation(): UserSessionRegistry.Participation =
        when (this) {
            ClientStateProto.CLIENT_STATE_ACTIVE -> UserSessionRegistry.Participation.ACTIVE
            ClientStateProto.CLIENT_STATE_STANDBY -> UserSessionRegistry.Participation.STANDBY
        }

    private fun PlaybackControlAction.toApi(): PlaybackAction =
        when (this) {
            PlaybackControlAction.PAUSE -> PlaybackAction.PAUSE
            PlaybackControlAction.RESUME -> PlaybackAction.RESUME
            PlaybackControlAction.SKIP -> PlaybackAction.SKIP
            PlaybackControlAction.STOP -> PlaybackAction.STOP
            PlaybackControlAction.SEEK -> PlaybackAction.SEEK
        }

    private fun TrackAddModeProto.toTrackAddMode(): TrackAddMode =
        when (this) {
            TrackAddModeProto.TRACK_ADD_MODE_NORMAL -> TrackAddMode.NORMAL
            TrackAddModeProto.TRACK_ADD_MODE_SKIP_AUTOPLAY -> TrackAddMode.SKIP_AUTOPLAY
            TrackAddModeProto.TRACK_ADD_MODE_PLAY_NOW -> TrackAddMode.PLAY_NOW
        }

    private fun buildSyncResponse(clientSendMonotonic: Long, serverRecvMonotonic: Long): SyncResponse =
        SyncResponse(
            client_send_monotonic = clientSendMonotonic,
            server_recv_monotonic = serverRecvMonotonic,
            server_send_monotonic = System.nanoTime(),
        )

    companion object {
        const val MIN_SUPPORTED_PROTOCOL_VERSION = 2
    }
}
