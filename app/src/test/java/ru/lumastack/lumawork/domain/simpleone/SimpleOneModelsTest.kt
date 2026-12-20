package ru.lumastack.lumawork.domain.simpleone

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.util.TimeZone

class SimpleOneModelsTest {
    @Test
    fun `SLA captions use the same minute hour and day bounds as iOS`() {
        val now = LocalDateTime.of(2026, 10, 16, 12, 0)
        val request = SimpleOneRequest("1", "REQ", deadline = "16.10.2026 12:00:30")
        assertEquals("Осталось 1 мин.", request.slaStatusText(now))
        assertEquals("Просрочено на 2 ч. 15 мин.", request.copy(deadline = "16.10.2026 09:45:00").slaStatusText(now))
        assertEquals("Осталось 2 дн. 3 ч.", request.copy(deadline = "18.10.2026 15:00:00").slaStatusText(now))
        assertEquals("Осталось 4 дн. 20 ч.", request.copy(deadline = "21.10.2026 08:30:00").slaStatusText(now))
        assertEquals("Осталось 23 ч. 59 мин.", request.copy(deadline = "17.10.2026 11:59:59").slaStatusText(now))
        assertEquals("Осталось 24 ч. 0 мин.", request.copy(deadline = "17.10.2026 12:00:00").slaStatusText(now))
        assertEquals("Осталось 1 дн. 0 ч.", request.copy(deadline = "17.10.2026 12:00:01").slaStatusText(now))
        assertEquals("Просрочено на 24 ч. 0 мин.", request.copy(deadline = "15.10.2026 12:00:00").slaStatusText(now))
        assertEquals("Просрочено на 1 дн. 0 ч.", request.copy(deadline = "15.10.2026 11:59:59").slaStatusText(now))
        assertEquals(null, request.copy(deadline = "").slaStatusText(now))
    }
    @Test
    fun `API UTC and localized XLSX deadlines represent the same local time`() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Simferopol"))
            val api = SimpleOneRequest("utc", "REQ", deadline = "2026-10-15 22:30:00")
            val xlsx = api.copy(deadline = "16.10.2026 01:30:00")
            assertEquals(LocalDateTime.of(2026, 10, 16, 1, 30), api.deadlineDateTime())
            assertEquals(xlsx.deadlineDateTime(), api.deadlineDateTime())
            assertEquals(false, api.isOverdue(LocalDateTime.of(2026, 10, 16, 1, 0)))
            assertEquals(true, api.isDueToday(java.time.LocalDate.of(2026, 10, 16)))
        } finally {
            TimeZone.setDefault(original)
        }
    }

    private val available = SimpleOneRequest(
        sysId = "1",
        number = "REQ1",
        incomingNumber = "SUTS-1",
        registeredAt = "2026-08-12 10:00:00",
        deadline = "2026-08-13 12:00:00",
        multicardState = "Работа в приложении",
        customer = "ООО Ромашка",
    )
    private val waiting = SimpleOneRequest(
        sysId = "2",
        number = "REQ2",
        registeredAt = "2026-08-12 11:00:00",
        deadline = "2026-08-12 12:00:00",
        multicardState = "В ожидании",
    )
    private val inProgress = SimpleOneRequest(
        sysId = "3",
        number = "REQ3",
        registeredAt = "2026-08-12 12:00:00",
        deadline = "2026-08-14 12:00:00",
        multicardState = "Выезд назначен",
    )

    @Test
    fun `active status filters match iOS semantics`() {
        val requests = listOf(available, waiting, inProgress)

        assertEquals(listOf("REQ1"), filtered(requests, ActiveRequestsStatusFilter.Available))
        assertEquals(listOf("REQ2"), filtered(requests, ActiveRequestsStatusFilter.Waiting))
        assertEquals(listOf("REQ3"), filtered(requests, ActiveRequestsStatusFilter.InProgress))
    }

    @Test
    fun `search covers incoming number and customer ignoring case`() {
        val requests = listOf(available, waiting)

        assertEquals(
            listOf("REQ1"),
            filterActiveRequests(
                requests,
                query = "ромашка",
                filter = ActiveRequestsStatusFilter.All,
                sortOrder = ActiveRequestsSortOrder.RegisteredAt,
            ).map { it.number },
        )
        assertEquals(
            listOf("REQ1"),
            filterActiveRequests(
                requests,
                query = "suts-1",
                filter = ActiveRequestsStatusFilter.All,
                sortOrder = ActiveRequestsSortOrder.RegisteredAt,
            ).map { it.number },
        )
    }

    @Test
    fun `active sort supports deadline and latest registration`() {
        val requests = listOf(available, waiting, inProgress)

        assertEquals(
            listOf("REQ2", "REQ1", "REQ3"),
            filterActiveRequests(
                requests,
                query = "",
                filter = ActiveRequestsStatusFilter.All,
                sortOrder = ActiveRequestsSortOrder.Deadline,
            ).map { it.number },
        )
        assertEquals(
            listOf("REQ3", "REQ2", "REQ1"),
            filterActiveRequests(
                requests,
                query = "",
                filter = ActiveRequestsStatusFilter.All,
                sortOrder = ActiveRequestsSortOrder.RegisteredAt,
            ).map { it.number },
        )
    }

    @Test fun `status counts and visible rows use the same search and keep equal dates stable`() {
        val other = available.copy(sysId = "4", number = "REQ4", multicardState = "")
        val index = ActiveRequestsIndex(listOf(available, waiting, other), ActiveRequestsSortOrder.Deadline)
        val result = index.query("  РОМашка ", ActiveRequestsStatusFilter.InProgress)
        assertEquals(listOf(other), result.visible)
        assertEquals(mapOf(
            ActiveRequestsStatusFilter.All to 2,
            ActiveRequestsStatusFilter.Available to 1,
            ActiveRequestsStatusFilter.InProgress to 1,
            ActiveRequestsStatusFilter.Waiting to 0,
        ), result.counts)
        assertEquals(listOf(waiting, available, other), index.query("", ActiveRequestsStatusFilter.All).visible)
        assertEquals(listOf(waiting), index.query("req2", ActiveRequestsStatusFilter.Waiting).visible)
    }

    private fun filtered(
        requests: List<SimpleOneRequest>,
        filter: ActiveRequestsStatusFilter,
    ): List<String> = filterActiveRequests(
        requests,
        query = "",
        filter = filter,
        sortOrder = ActiveRequestsSortOrder.RegisteredAt,
    ).map { it.number }
}
