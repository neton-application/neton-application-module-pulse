package logic

import dto.PageResponse
import model.PulseEvent
import neton.database.dsl.*
import table.PulseEventTable
import neton.core.annotations.Logic

@Logic
class PulseApmQueryLogic {
    suspend fun page(
        pageNo: Int = 1,
        pageSize: Int = 20,
        kind: String = "Crash",  // Crash | Error | Performance | Network
        sessionId: String? = null,
        projectId: String? = null,
        days: Int? = null,
    ): PageResponse<PulseEvent> {
        if (kind !in setOf("Crash", "Error", "Performance", "Network")) {
            return PageResponse(emptyList(), 0, pageNo.coerceAtLeast(1), pageSize.coerceIn(1, 200), 0)
        }
        val size = pageSize.coerceIn(1, 200); val no = pageNo.coerceAtLeast(1)
        val since = days?.coerceIn(1, 30)?.let {
            kotlin.time.Clock.System.now().toEpochMilliseconds() - it * 86_400_000L
        }
        val r = PulseEventTable.query {
            where {
                and(
                    PulseEvent::kind eq kind,
                    whenPresent(sessionId?.takeIf { it.isNotBlank() }) { PulseEvent::sessionId eq it },
                    whenPresent(projectId?.takeIf { it.isNotBlank() }) { PulseEvent::projectId eq it },
                    whenPresent(since) { PulseEvent::ts ge it },
                )
            }
            orderBy(PulseEvent::id.desc())
        }.page(no, size)
        return PageResponse(r.items, r.total, no, size, r.totalPages)
    }
}
