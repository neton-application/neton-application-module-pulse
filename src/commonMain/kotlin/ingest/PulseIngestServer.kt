@file:OptIn(ExperimentalForeignApi::class)

package ingest

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import neton.core.annotations.Service
import neton.core.service.DrainableService
import neton.core.service.ServiceReadiness
import msgtrans.transport.Connection
import neton.logging.Logger
import logic.PulseAppLogic
import logic.PulseConnectionLogic
import queue.PulseQueue
import logic.UpdateCheckResult
import platform.posix.getenv
import kotlin.time.TimeSource

/** One reactor and a fresh set of bounded request queues per service generation. */
@Service("pulse-msgtrans-ingest")
class PulseIngestServer(
    private val queue: PulseQueue,
    private val apps: PulseAppLogic,
    private val connections: PulseConnectionLogic,
    private val log: Logger,
    private val readiness: ServiceReadiness,
    private val host: String = defaultHost(),
    private val port: Int = defaultPort(),
) : DrainableService {

    private val listener = PulseListener(host, port, {
        log.info("pulse msgtrans ingest listening on $host:$port (queue=${PulseQueue.WORK})")
        readiness.ready()
    }, ::configureConnection)

    /**
     * Batches waiting to be put on Redis, each carrying the deferred the reactor is suspended on.
     *
     * The reactor cannot touch Redis — the client belongs to the main scope — so a request crosses
     * over, waits for the enqueue to actually succeed, and only then acknowledges. The previous
     * version fired the payload at a channel and acknowledged unconditionally, which meant that
     * under load a client was told its events were delivered while they were being dropped on the
     * floor: the SDK's retry-on-failure design was defeated by an ack that promised nothing.
     */
    private val batches = Channel<PendingBatch>(capacity = 1024)

    /**
     * Update checks need the database, and the database client belongs to the main scope — the
     * reactor thread must never touch it. So the reactor hands the question over with a deferred
     * attached and suspends on it; the main scope answers and completes it, which resumes the
     * reactor coroutine back on its own thread.
     */
    private val updateQueries = Channel<UpdateQuery>(capacity = 256)
    private val clientConnectRequests = Channel<ClientConnectQuery>(capacity = 256)
    private val heartbeats = Channel<HeartbeatQuery>(capacity = 1024)
    private val disconnects = Channel<String>(capacity = 1024)

    private val drained = CompletableDeferred<Unit>()

    override suspend fun beforeDrain() {
        listener.drain()
        // Neton cancels the service job as soon as the drain hooks return. Keep
        // the database and Redis handlers alive until the reactor and its close
        // callbacks have finished. The supervisor owns the shutdown deadline.
        drained.await()
    }

    override suspend fun run() {
        try {
            coroutineScope {
                startHandlers()
                val history = launch {
                    while (isActive) {
                        try {
                            connections.expireHistory(nowMs())
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Exception) {
                            log.warn("pulse history expiry failed: ${failure::class.simpleName}")
                        }
                        delay(PulseConnectionLogic.HEARTBEAT_MS)
                    }
                }
                try {
                    listener.run()
                } finally {
                    history.cancel()
                    batches.close()
                    updateQueries.close()
                    clientConnectRequests.close()
                    heartbeats.close()
                }
            }
        } finally {
            drained.complete(Unit)
        }
    }

    private fun CoroutineScope.startHandlers() {
        // Main-scope coroutine: put received batches on the queue and report the outcome back.
        launch {
            for (pending in batches) {
                val decoded = try {
                    IngestCodec.decodeBatch(pending.payload)
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    log.warn("pulse ingest rejected malformed batch: ${t.message}")
                    pending.reply.complete(PulseWireResponse(400, "invalid event batch", false))
                    continue
                }
                pending.connectedClient.batchIdentityRejection(decoded.identity)?.let { rejection ->
                    log.warn("pulse ingest rejected connection identity mismatch: $rejection")
                    pending.reply.complete(PulseWireResponse(403, rejection, false))
                    continue
                }
                val response = try {
                    val text = pending.payload.decodeToString()
                    val identity = decoded.identity
                    val rejected = apps.ingestRejection(
                        identity.projectId, identity.platform, identity.packageName,
                    )
                    if (rejected == null) {
                        queue.accept(decoded, text, nowMs())
                    } else {
                        // Permanent configuration rejection. Keep the raw batch in dead letters as
                        // evidence, acknowledge it so the client does not retry forever, and let an
                        // operator loosen the policy then replay if the package is legitimate.
                        queue.reject(text, rejected.detail, nowMs())
                        log.warn("pulse ingest rejected: ${rejected.detail}")
                    }
                    PulseWireResponse(code = 0, data = true)
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    log.warn("pulse ingest enqueue failed: ${t.message}")
                    PulseWireResponse(code = 503, msg = "event queue unavailable", data = false)
                }
                pending.reply.complete(response)
            }
        }
        // CLIENT_CONNECT is the first request on a connection. Database-backed App/package policy
        // stays on the main scope; the reactor receives only the immutable accepted identity.
        launch {
            // This job owns the producers. Close their channel only after the
            // last registered connection has delivered its close notification.
            try {
                coroutineScope {
                    for (query in clientConnectRequests) {
                        // Slow storage can outlive a client timeout. A queued, closed
                        // socket must not replace a newer registration on recovery.
                        if (query.closed.isCompleted || query.enqueued.elapsedNow().inWholeMilliseconds >= 10_000) {
                            query.reply.complete(ClientConnectDecision(IngestCodec.encodeClientConnectResponse(
                                PulseWireResponse(code = 503, msg = "registration expired"),
                            )))
                            continue
                        }
                        val request = try {
                            IngestCodec.decodeClientConnect(query.payload)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            query.reply.complete(ClientConnectDecision(IngestCodec.encodeClientConnectResponse(
                                PulseWireResponse(code = 400, msg = "invalid CLIENT_CONNECT payload"),
                            )))
                            continue
                        }
                        val queuedMs = query.enqueued.elapsedNow().inWholeMilliseconds
                        val started = TimeSource.Monotonic.markNow()
                        val decision = try {
                            val invalid = clientConnectRejection(request)
                                ?: apps.ingestRejection(request.appId, request.platform, request.packageName)?.detail
                            if (invalid != null) {
                                ClientConnectDecision(
                                    IngestCodec.encodeClientConnectResponse(
                                        PulseWireResponse(code = 403, msg = invalid),
                                    ),
                                )
                            } else {
                                val collectKinds = apps.collectKinds(request.appId, request.platform)
                                val connectionId = newConnectionId()
                                check(!query.closed.isCompleted) { "connection closed during registration" }
                                connections.connected(request, connectionId, nowMs())
                                val connectedClient = ConnectedClient(request, connectionId)
                                ClientConnectDecision(
                                    IngestCodec.encodeClientConnectResponse(
                                        PulseWireResponse(
                                            code = 0,
                                            data = ClientConnectResult(
                                                connected = true,
                                                protocolVersion = request.protocolVersion,
                                                connectionId = connectionId,
                                                serverTimeMs = nowMs(),
                                                collectKinds = collectKinds,
                                            ),
                                        ),
                                    ),
                                    connectedClient,
                                )
                            }
                        } catch (t: CancellationException) {
                            throw t
                        } catch (t: Throwable) {
                            ClientConnectDecision(
                                IngestCodec.encodeClientConnectResponse(
                                    PulseWireResponse(code = 503, msg = "registration service unavailable"),
                                ),
                            )
                        }
                        val handlerMs = started.elapsedNow().inWholeMilliseconds
                        if (queuedMs + handlerMs >= 1_000) {
                            log.warn("pulse registration slow queueMs=$queuedMs handlerMs=$handlerMs closed=${query.closed.isCompleted}")
                        }
                        decision.connectedClient?.let { client ->
                            trackDisconnect(query.closed, client.connectionId, disconnects)
                        }
                        query.reply.complete(decision)
                    }
                }
            } finally {
                disconnects.close()
            }
        }
        launch {
            for (query in heartbeats) {
                val response = try {
                    val heartbeat = IngestCodec.decodeHeartbeat(query.payload)
                    val data = connections.heartbeat(query.connectedClient, heartbeat, nowMs())
                    // The policy rides the heartbeat as well as the connect, so turning a data
                    // kind off in the console takes effect within one heartbeat instead of
                    // waiting for every device to reconnect.
                    PulseWireResponse(
                        code = 0,
                        data = data.copy(
                            collectKinds = apps.collectKinds(
                                query.connectedClient.request.appId,
                                query.connectedClient.request.platform,
                            ),
                        ),
                    )
                } catch (_: logic.ExpiredHeartbeat) {
                    // Force a fresh registration on resume, including older SDKs.
                    query.reply.complete(null)
                    continue
                } catch (t: IllegalArgumentException) {
                    PulseWireResponse(code = 403, msg = t.message)
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    log.warn("pulse heartbeat failed: ${t.message}")
                    PulseWireResponse(code = 503, msg = "heartbeat service unavailable")
                }
                query.reply.complete(IngestCodec.encodeHeartbeatResponse(response))
            }
        }
        launch {
            for (connectionId in disconnects) {
                retryCleanup(
                    onFailure = { log.warn("pulse disconnect tracking failed: ${it.message}") },
                ) { connections.disconnected(connectionId, nowMs()) }
            }
        }
        // Main-scope coroutine: answer update checks, which need the database.
        launch {
            for (query in updateQueries) {
                val answer = try {
                    val req = IngestCodec.json.decodeFromString(UpdateCheckRequest.serializer(), query.payload.decodeToString())
                    val rejection = query.connectedClient.updateRequestRejection(req)
                    if (rejection != null) PulseWireResponse(code = 403, msg = rejection)
                    else {
                        val result = apps.checkUpdate(req.platform, req.appKey, req.packageName, req.buildNumber)
                        PulseWireResponse(code = 0, data = result)
                    }
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    log.warn("pulse update check failed: ${t.message}")
                    // The client treats any non-zero response as "no update", so startup remains
                    // fail-open while the wire still reports the failure honestly.
                    PulseWireResponse<UpdateCheckResult>(code = 500, msg = "update check failed")
                }
                query.reply.complete(IngestCodec.encodeUpdateResponse(answer))
            }
        }
    }

    private fun configureConnection(conn: Connection) {
        var connectedClient: ConnectedClient? = null
        // A peer can disappear during the database round trip, before
        // connectedClient is published to the request handler.
        val closed = CompletableDeferred<Unit>()
        conn.onClose { closed.complete(Unit) }
        conn.onRequest { payload, bizType ->
            when (bizType) {
                PulseBizType.CLIENT_CONNECT -> {
                    if (connectedClient != null) return@onRequest IngestCodec.encodeClientConnectResponse(
                        PulseWireResponse(code = 409, msg = "CLIENT_CONNECT already completed"),
                    )
                    val reply = CompletableDeferred<ClientConnectDecision>()
                    if (clientConnectRequests.trySend(ClientConnectQuery(payload, reply, closed)).isFailure) {
                        IngestCodec.encodeClientConnectResponse(
                            PulseWireResponse(code = 429, msg = "CLIENT_CONNECT service overloaded"),
                        )
                    } else {
                        val decision = reply.await()
                        decision.connectedClient?.let { connectedClient = it }
                        decision.payload
                    }
                }
                PulseBizType.CLIENT_HEARTBEAT -> {
                    val auth = connectedClient ?: return@onRequest IngestCodec.encodeEmptyResponse(
                        PulseWireResponse(code = 401, msg = "CLIENT_CONNECT is required before this request"),
                    )
                    val reply = CompletableDeferred<ByteArray?>()
                    if (heartbeats.trySend(HeartbeatQuery(payload, auth, reply)).isSuccess) {
                        reply.await() ?: run {
                            conn.close()
                            IngestCodec.encodeHeartbeatResponse(PulseWireResponse(code = 410, msg = "registration expired"))
                        }
                    } else IngestCodec.encodeHeartbeatResponse(
                        PulseWireResponse(code = 429, msg = "heartbeat service overloaded"),
                    )
                }
                PulseBizType.CLIENT_APP_UPDATE_CHECK -> {
                    val auth = connectedClient ?: return@onRequest IngestCodec.encodeEmptyResponse(
                        PulseWireResponse(code = 401, msg = "CLIENT_CONNECT is required before this request"),
                    )
                    val reply = CompletableDeferred<ByteArray>()
                    if (updateQueries.trySend(UpdateQuery(payload, auth, reply)).isSuccess) reply.await()
                    else IngestCodec.encodeUpdateResponse(
                        PulseWireResponse(code = 429, msg = "update service overloaded"),
                    )
                }
                PulseBizType.CLIENT_EVENT_BATCH_UPLOAD -> {
                    val auth = connectedClient ?: return@onRequest IngestCodec.encodeEmptyResponse(
                        PulseWireResponse(code = 401, msg = "CLIENT_CONNECT is required before this request"),
                    )
                    // Acknowledge only once the batch is on the queue. Throwing here
                    // fails the client's request, which is exactly what makes it keep
                    // the batch and send it again — an ack has to mean "durable".
                    val reply = CompletableDeferred<PulseWireResponse<Boolean>>()
                    val handed = batches.trySend(PendingBatch(payload, auth, reply)).isSuccess
                    val response = if (handed) reply.await() else
                        PulseWireResponse(code = 429, msg = "ingest overloaded", data = false)
                    IngestCodec.encodeUploadResponse(response)
                }
                PulseBizType.CLIENT_CRASH_BATCH_UPLOAD,
                PulseBizType.CLIENT_CONFIG_PULL,
                PulseBizType.BIDIRECTIONAL_CONTROL_RPC,
                -> IngestCodec.encodeEmptyResponse(
                    PulseWireResponse(code = 501, msg = "pulse biz_type=$bizType is allocated but not implemented"),
                )
                else -> IngestCodec.encodeEmptyResponse(
                    PulseWireResponse(code = 404, msg = "unsupported pulse biz_type=$bizType"),
                )
            }
        }
    }

    /** One update check in flight: the raw request and where to put the answer. */
    private class UpdateQuery(
        val payload: ByteArray,
        val connectedClient: ConnectedClient,
        val reply: CompletableDeferred<ByteArray>,
    )

    /** One batch in flight: the raw payload and whether it made it onto the queue. */
    private class PendingBatch(
        val payload: ByteArray,
        val connectedClient: ConnectedClient,
        val reply: CompletableDeferred<PulseWireResponse<Boolean>>,
    )

    private class ClientConnectQuery(
        val payload: ByteArray,
        val reply: CompletableDeferred<ClientConnectDecision>,
        val closed: Deferred<Unit>,
        val enqueued: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow(),
    )

    private class HeartbeatQuery(
        val payload: ByteArray,
        val connectedClient: ConnectedClient,
        val reply: CompletableDeferred<ByteArray?>,
    )

    private data class ClientConnectDecision(
        val payload: ByteArray,
        val connectedClient: ConnectedClient? = null,
    )

    private fun clientConnectRejection(request: ClientConnectRequest): String? = when {
        request.protocolVersion != 2 -> "unsupported Pulse protocol version ${request.protocolVersion}"
        request.appId.isBlank() -> "missing App ID"
        request.deviceId.isBlank() -> "missing device ID"
        request.installationId.isBlank() -> "missing installation ID"
        request.platform.isBlank() -> "missing platform"
        request.deviceType.isBlank() -> "missing device type"
        else -> null
    }

    private fun newConnectionId(): String = buildString(32) {
        val alphabet = "0123456789abcdef"
        repeat(32) { append(alphabet[kotlin.random.Random.nextInt(alphabet.length)]) }
    }

    private fun nowMs(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

    companion object {
        fun defaultPort(): Int = getenv("PULSE_INGEST_PORT")?.toKString()?.toIntOrNull() ?: 6000

        /** SDK ingest is public by default; `PULSE_INGEST_HOST=127.0.0.1` keeps a local stack on loopback. */
        fun defaultHost(): String = getenv("PULSE_INGEST_HOST")?.toKString()?.trim()?.takeIf { it.isNotEmpty() } ?: "0.0.0.0"
    }
}
