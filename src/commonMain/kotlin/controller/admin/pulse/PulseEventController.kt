package controller.admin.pulse

import dto.PageResponse
import logic.PulseEventQueryLogic
import model.PulseEvent
import neton.core.annotations.*

/** Analytics event browser: paginated pulse_events, filterable by kind / name / session. */
@Controller("/pulse/event")
class PulseEventController(private val queries: PulseEventQueryLogic) {
    @Get("/page")
    @Permission("pulse:event:list")
    suspend fun page(
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 20,
        @Query kind: String? = null,
        @Query name: String? = null,
        @Query sessionId: String? = null,
        @Query projectId: String? = null,
        @Query days: Int? = null,
    ): PageResponse<PulseEvent> =
        queries.page(pageNo, pageSize, kind, name, sessionId, projectId, days)

    @Get("/get/{id}")
    @Permission("pulse:event:list")
    suspend fun get(@PathVariable id: Long): PulseEvent? = queries.get(id)
}
