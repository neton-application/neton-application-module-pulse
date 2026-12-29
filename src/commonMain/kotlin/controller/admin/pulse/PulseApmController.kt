package controller.admin.pulse

import dto.PageResponse
import logic.PulseApmQueryLogic
import model.PulseEvent
import neton.core.annotations.*

/**
 * APM browser (Bugly / U-APM style). Crashes and errors, and performance samples, are the same
 * pulse_events rows filtered by kind. Defaults to Crash; the UI switches kind via a tab.
 */
@Controller("/pulse/apm")
class PulseApmController(private val queries: PulseApmQueryLogic) {
    @Get("/page")
    @Permission("pulse:apm:list")
    suspend fun page(
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 20,
        @Query kind: String = "Crash",  // Crash | Error | Performance | Network
        @Query sessionId: String? = null,
        @Query projectId: String? = null,
        @Query days: Int? = null,
    ): PageResponse<PulseEvent> =
        queries.page(pageNo, pageSize, kind, sessionId, projectId, days)
}
