package logic

import ingest.ClientConnectRequest
import ingest.ClientHeartbeatRequest
import ingest.ClientHeartbeatResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.redis.RedisClient

@Serializable
data class PulseOnlineConnection(
    val connectionId: String,
    val projectId: String,
    val deviceId: String,
    val installationId: String,
    val platform: String,
    val deviceType: String,
    val packageName: String? = null,
    val appVersion: String? = null,
    val buildNumber: Long = 0,
    val sdkVersion: String,
    val capabilities: List<String> = emptyList(),
    val connectedAt: Long,
    val lastHeartbeatAt: Long,
)

@Serializable
data class PulseSdkVersionCount(val sdkVersion: String, val devices: Long, val sessions: Long)

@Serializable
data class PulseConnectionSummary(
    val online: Int,
    val activeLast5Minutes: Long,
    val sdkVersions: List<PulseSdkVersionCount>,
)

/** Durable connection history plus a short-lived Redis view of clients that are online now. */
@neton.core.annotations.Logic(logger = "logic.pulse-connections")
class PulseConnectionLogic(
    private val db: DbContext,
    private val redis: RedisClient,
) {
    // Redis can lose a key during promotion. Expire only by durable heartbeat,
    // with ten missed intervals of grace and no waits on in-flight row updates.
    internal suspend fun expireHistory(nowMs: Long) {
        db.transaction {
            execute("SET LOCAL lock_timeout = '500ms'", emptyMap())
            execute(EXPIRE_HISTORY, mapOf("cutoff" to nowMs - 10 * HEARTBEAT_MS, "now" to nowMs))
        }
    }

    suspend fun connected(request: ClientConnectRequest, connectionId: String, nowMs: Long) {
        val online = request.toOnline(connectionId, nowMs)
        // A process restart cannot always run every socket close callback. Once the same stable
        // device authenticates a replacement connection, close any unfinished history row so
        // PostgreSQL never claims that two sessions from that device are still open forever.
        // Serialize registrations for one project/device across replicas. The
        // UPDATE must take its snapshot after the previous transaction commits.
        val replaced = db.transaction {
            // Bound lock contention below the SDK request deadline. SET LOCAL
            // never leaks this policy to the next borrower of the connection.
            execute("SET LOCAL lock_timeout = '1000ms'", emptyMap())
            fetchAll(
                "SELECT 1 AS locked FROM pg_advisory_xact_lock(hashtextextended(:slot, 0))",
                mapOf("slot" to "${online.projectId.length}:${online.projectId}${online.deviceId}"),
            )
            val previous = fetchAll(
                """UPDATE pulse_client_connections
                   SET disconnected_at=:now, disconnect_reason='replaced_by_reconnect'
                   WHERE project_id=:project_id AND device_id=:device_id
                     AND connection_id<>:connection_id AND disconnected_at IS NULL RETURNING connection_id""",
                mapOf(
                    "now" to nowMs,
                    "project_id" to online.projectId,
                    "device_id" to online.deviceId,
                    "connection_id" to connectionId,
                ),
            )
            execute(
                """
                INSERT INTO pulse_client_connections
                  (connection_id, project_id, device_id, installation_id, platform, device_type,
                   package_name, app_version, build_number, sdk_version, capabilities,
                   connected_at, last_heartbeat_at)
                VALUES
                  (:connection_id, :project_id, :device_id, :installation_id, :platform, :device_type,
                   :package_name, :app_version, :build_number, :sdk_version, :capabilities,
                   :connected_at, :last_heartbeat_at)
                ON CONFLICT (connection_id) DO NOTHING
                """.trimIndent(),
                online.params(),
            )
            previous
        }
        putOnline(online, replaced.map { it.string("connection_id") })
    }

    suspend fun heartbeat(
        connected: ingest.ConnectedClient,
        heartbeat: ClientHeartbeatRequest,
        nowMs: Long,
    ): ClientHeartbeatResult {
        require(heartbeat.connectionId == connected.connectionId) { "heartbeat connection ID mismatch" }
        require(heartbeat.sdkVersion.isBlank() || heartbeat.sdkVersion == connected.request.sdkVersion) {
            "heartbeat SDK version mismatch"
        }
        // A superseded socket must not refresh either its history or its TTL.
        val active = db.fetchAll(
            """UPDATE pulse_client_connections SET last_heartbeat_at=:now
               WHERE connection_id=:id AND disconnected_at IS NULL RETURNING connected_at""",
            mapOf("now" to nowMs, "id" to connected.connectionId),
        ).singleOrNull()
        if (active == null) {
            val expired = db.fetchAll(
                """SELECT 1 AS expired FROM pulse_client_connections
                   WHERE connection_id=:id AND disconnect_reason='heartbeat_expired'""",
                mapOf("id" to connected.connectionId),
            )
            if (expired.isNotEmpty()) throw ExpiredHeartbeat()
        }
        requireNotNull(active) { "Pulse connection closed or replaced" }
        putOnline(connected.request.toOnline(connected.connectionId, nowMs).copy(
            connectedAt = active.long("connected_at"),
        ))
        return ClientHeartbeatResult(true, nowMs, heartbeatIntervalMs = HEARTBEAT_MS)
    }

    suspend fun disconnected(connectionId: String, nowMs: Long, reason: String = "socket_closed") {
        db.execute(
            """UPDATE pulse_client_connections
               SET disconnected_at=COALESCE(disconnected_at,:now), disconnect_reason=COALESCE(disconnect_reason,:reason)
               WHERE connection_id=:id""",
            mapOf("now" to nowMs, "reason" to reason, "id" to connectionId),
        )
        // Redis expiry is a fallback. Never skip the durable close on cache failure.
        redis.delete(key(connectionId))
    }

    suspend fun listOnline(projectId: String? = null): List<PulseOnlineConnection> {
        val result = ArrayList<PulseOnlineConnection>()
        redis.collectScanKeys("$ONLINE_PREFIX*") { redisKey ->
            redis.getValue(redisKey)?.let { raw ->
                runCatching { json.decodeFromString(PulseOnlineConnection.serializer(), raw) }
                    .getOrNull()
                    ?.takeIf { projectId.isNullOrBlank() || it.projectId == projectId }
                    ?.let(result::add)
            }
        }
        // A reconnect creates a new connection ID. The old key may remain until its short TTL
        // expires when a process dies before the close callback is drained. This screen answers
        // "how many devices are online", so keep only the newest live connection per stable
        // device instead of briefly counting both sockets.
        // A lagging replica can resurrect a replaced key without its tombstone.
        // Filter before deduplication, even if only the old key survived.
        val active = mutableSetOf<String>()
        for (batch in result.map { it.connectionId }.distinct().chunked(128)) {
            val params = batch.indices.associate { "cid$it" to batch[it] }
            val ids = params.keys.joinToString(",") { ":$it" }
            db.fetchAll(
                "SELECT connection_id FROM pulse_client_connections WHERE disconnected_at IS NULL AND connection_id IN ($ids)",
                params,
            ).forEach { active.add(it.string("connection_id")) }
        }
        return result.filter { it.connectionId in active }
            .groupBy { it.projectId to it.deviceId }
            .values
            .map { connections -> connections.maxBy { it.connectedAt } }
            .sortedByDescending { it.lastHeartbeatAt }
    }

    suspend fun summary(projectId: String? = null): PulseConnectionSummary {
        val online = listOnline(projectId)
        val projectWhere = if (projectId.isNullOrBlank()) "" else "AND project_id=:project_id"
        fun queryParams(timeName: String, timeValue: Long): MutableMap<String, Any?> =
            HashMap<String, Any?>().apply {
                put(timeName, timeValue)
                if (!projectId.isNullOrBlank()) put("project_id", projectId)
            }
        val active = db.fetchAll(
            """SELECT COUNT(DISTINCT device_id) AS count FROM pulse_events
               WHERE ts >= :since $projectWhere AND device_id IS NOT NULL AND device_id <> ''""",
            queryParams("since", nowMs() - 5 * 60_000),
        ).first().long("count")
        val sdkRows = db.fetchAll(
            """SELECT sdk_version, COUNT(DISTINCT device_id) AS devices,
                      COUNT(DISTINCT session_id) AS sessions
               FROM pulse_events
               WHERE ts >= :sdk_since $projectWhere AND sdk_version IS NOT NULL AND sdk_version <> ''
               GROUP BY sdk_version ORDER BY devices DESC, sdk_version DESC""",
            queryParams("sdk_since", nowMs() - 30L * 24 * 60 * 60_000),
        )
        return PulseConnectionSummary(
            online.size,
            active,
            sdkRows.map { PulseSdkVersionCount(it.string("sdk_version"), it.long("devices"), it.long("sessions")) },
        )
    }

    private suspend fun putOnline(value: PulseOnlineConnection, replaced: List<String> = emptyList()) {
        val cacheKey = key(value.connectionId)
        val keys = buildList {
            for (id in listOf(value.connectionId) + replaced) {
                add(key(id))
                add("pulse:replaced:$id")
            }
        }
        val published = redis.evalToLong(
            PUBLISH_ONLINE, keys,
            listOf(json.encodeToString(PulseOnlineConnection.serializer(), value), ONLINE_TTL_SECONDS.toString()),
        )
        checkNotNull(published) { "Unconfirmed Pulse online state" }
        require(published == 1L) { "Pulse connection closed or replaced" }
        // Replacement or close can delete this key between the SQL write and
        // Redis SET. Check after publishing, touching only this socket's key.
        val active = db.fetchAll(
            "SELECT connection_id FROM pulse_client_connections WHERE connection_id=:id AND disconnected_at IS NULL",
            mapOf("id" to value.connectionId),
        )
        if (active.isEmpty()) {
            redis.delete(cacheKey)
            throw IllegalArgumentException("Pulse connection closed or replaced")
        }
    }

    private fun ClientConnectRequest.toOnline(connectionId: String, nowMs: Long) = PulseOnlineConnection(
        connectionId, appId, deviceId, installationId, platform, deviceType, packageName,
        appVersion, buildNumber, sdkVersion.ifBlank { "unknown" }, capabilities, nowMs, nowMs,
    )

    private fun PulseOnlineConnection.params(): Map<String, Any?> = mapOf(
        "connection_id" to connectionId, "project_id" to projectId, "device_id" to deviceId,
        "installation_id" to installationId, "platform" to platform, "device_type" to deviceType,
        "package_name" to packageName, "app_version" to appVersion, "build_number" to buildNumber,
        "sdk_version" to sdkVersion,
        "capabilities" to json.encodeToString(ListSerializer(String.serializer()), capabilities),
        "connected_at" to connectedAt, "last_heartbeat_at" to lastHeartbeatAt,
    )

    private fun key(connectionId: String) = "$ONLINE_PREFIX$connectionId"
    private fun nowMs() = kotlin.time.Clock.System.now().toEpochMilliseconds()

    companion object {
        // Each pair is the public online key and a short-lived replacement
        // marker outside the online scan. Fence late heartbeats in the same
        // operation as publishing the successor, even on rapid A -> B -> C.
        internal const val EXPIRE_HISTORY = """
            WITH stale AS (
                SELECT id FROM pulse_client_connections
                WHERE disconnected_at IS NULL AND last_heartbeat_at < :cutoff
                ORDER BY last_heartbeat_at, id LIMIT 256 FOR UPDATE SKIP LOCKED
            )
            UPDATE pulse_client_connections AS c
            SET disconnected_at=:now, disconnect_reason='heartbeat_expired'
            FROM stale WHERE c.id=stale.id AND c.disconnected_at IS NULL
              AND c.last_heartbeat_at < :cutoff
        """

        private const val PUBLISH_ONLINE = """
            for i=3,#KEYS,2 do
                redis.call('SET', KEYS[i+1], '1', 'EX', ARGV[2])
                redis.call('DEL', KEYS[i])
            end
            if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end
            redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
            return 1
        """
        const val HEARTBEAT_MS = 60_000L
        const val ONLINE_TTL_SECONDS = 150
        private const val ONLINE_PREFIX = "pulse:online:"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

internal class ExpiredHeartbeat : Exception()
