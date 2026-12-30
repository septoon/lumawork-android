package ru.lumastack.lumawork.ui.requests

import org.junit.Assert.*
import org.junit.Test
import ru.lumastack.lumawork.domain.coordination.*
import ru.lumastack.lumawork.domain.simpleone.*
import ru.lumastack.lumawork.ui.coordination.CoordinationUiState

class RequestMapTest {
    private val a = SimpleOneRequest("1", "REQ1", address = "Город, улица, 12", assignedUserId = "alice")
    private val b = a.copy(sysId = "2", number = "REQ2", assignedUserId = "bob")

    @Test fun shareOnlyMatchingAddresses() {
        assertEquals(addressKey(a.address, a.id), addressKey("город,улица, 12", b.id))
        assertNotEquals(addressKey(a.address, a.id), addressKey(a.address + "А", b.id))
        assertNotEquals(addressKey("", a.id), addressKey("", b.id))
        assertFalse(addressKey(a.address, a.id).contains("улица"))
    }

    @Test fun validCoordinatesAndPriority() {
        listOf(null, "", "0,0", "NaN,23", "86,9", "40,190", "1,2,3").forEach { assertNull(RequestPoint.parse(it)) }
        assertEquals(RequestPoint(51.5, -0.12), RequestPoint.parse("51.5,-0.12"))
        assertTrue(urgentPriority("Высокий"))
        assertFalse(urgentPriority("Несрочный"))
    }

    @Test fun coordinationUsesSelectedEngineerAndOwnWarehouseOnly() {
        val group = CoordinationRequestGroup(listOf(a, b))
        val state = CoordinationUiState(isAuthorized = true, simpleOneUserId = "alice",
            snapshot = CoordinationSnapshot("alice", mapOf(CoordinationRegion.Alushta.name to group)),
            selectedEngineerId = a.coordinationEngineerKey())
        assertEquals(listOf(a), state.engineerRequests)
        assertEquals("Склад", ownWarehouse("Склад", "alice", state.engineerRequests))
        assertNull(ownWarehouse("Склад", "alice", state.copy(selectedEngineerId = b.coordinationEngineerKey()).engineerRequests))
        assertNull(ownWarehouse("Склад", "alice", group.requests))
        assertNull(ownWarehouse("Склад", "alice", emptyList()))
        assertNull(ownWarehouse("  ", "alice", listOf(a)))
        assertNull(ownWarehouse("Склад", "alice", listOf(a.copy(assignedUserId = ""))))
    }

    @Test fun activeSearchKeepsBothIdsAtOneAddress() {
        val index = ActiveRequestsIndex(listOf(a, b), ActiveRequestsSortOrder.RegisteredAt)
        assertEquals(setOf("1", "2"), index.query("улица", ActiveRequestsStatusFilter.All).visible.map { it.id }.toSet())
        assertEquals(listOf(b), index.query("REQ2", ActiveRequestsStatusFilter.All).visible)
    }
}
