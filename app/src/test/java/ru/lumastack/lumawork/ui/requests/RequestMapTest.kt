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

    @Test fun preserveWholeHouseNumber() {
        fun parse(raw: String) = CrimeaAddress.parse(ru.lumastack.lumawork.domain.requests.normalizedClosedAddress(raw, forMap = true))
        val letter = requireNotNull(parse("Крым, г. Алушта, ул. 15-го Апреля, д. 10 Я"))
        assertEquals("алушта", letter.locality)
        assertEquals("15-го апреля улица", letter.alternate)
        assertEquals("10я", letter.house)
        assertEquals("10я", letter.originalHouse)
        assertEquals(addressKey("г. Алушта, ул 15-го Апреля, д 10я", "1"),
            addressKey("Алушта, 15-го Апреля ул., 10 Я", "2"))
        assertEquals("10/2я", parse("Алушта, ул. 15-го Апреля, 10/2Я")?.house)
        assertEquals("10к2", parse("Алушта, ул 15-го Апреля, 10, корп. 2")?.house)
        assertEquals("10стр.2", parse("Алушта, ул 15-го Апреля, 10, стр. 2")?.house)
        assertEquals("15-го апреля улица", parse("Алушта, 15-го Апреля ул., 35г")?.street)
        assertNull(parse("ул. 15-го Апреля, 10"))
        assertNull(parse("Алушта, ул 15-го Апреля"))
        assertNull(parse(""))
        assertEquals("маслово", parse("Маслово, ул Примерная, д 999")?.locality)
        assertNull(parse("Луговое, ул Примерная, д 999"))
        assertNotEquals(addressKey("Алушта, ул 15-го Апреля, д 10я", "1"),
            addressKey("Алушта, ул 15-го Апреля, д 10", "2"))
    }

    @Test fun apiRequiresCompleteValidCoordinates() {
        assertNull(RequestPoint.api(mapOf("latitude" to "44")))
        assertNull(RequestPoint.api(mapOf("latitude" to "44", "longitude" to "200")))
        assertEquals(RequestPoint(44.5, 34.5), RequestPoint.api(mapOf("Широта" to "44,5", "Долгота" to "34.5")))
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
