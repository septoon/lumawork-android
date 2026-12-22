package ru.lumastack.lumawork.domain.requests

import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest

class ClosedRequestsQueryTest {
    @Test fun crimeaRegionAbbreviationsKeepDzhankoyStreetAndHouse() {
        for (region in listOf("КРЫМ РЕСП.", "Крым респ", "Крым респ..", "Респ Крым", "Респ. Крым", "  рЕсП.   КРЫМ ")) {
            val prefix = "$region, ДЖАНКОЙСКИЙ Р-Н"
            assertEquals("Джанкой, Маслово, ул. Мира, д. 17/2А",
                normalizedClosedAddress("$prefix, С. МАСЛОВО, ул. Мира, д. 17/2А"))
            assertEquals("Джанкой, Краснодольное, УЛ. САДОВАЯ, 9Б",
                normalizedClosedAddress("$prefix, С. КРАСНОДОЛЬНОЕ, УЛ. САДОВАЯ, 9Б"))
        }
    }

    @Test fun fullLocalityDirectory() {
        val json = javaClass.getResourceAsStream("/crimea-localities.json")!!.bufferedReader().use { it.readText() }
        val rows = Json.parseToJsonElement(json).jsonObject.getValue("localities").jsonArray
        assertEquals(1061, rows.size)
        for (row in rows) {
            fun field(key: String) = row.jsonObject.getValue(key).jsonPrimitive.content
            val name = field("name")
            val center = field("adminCenter")
            val region = field("region")
            val raw = listOf(region, field("municipality"), name, "ул. Ялта", "17/2А").joinToString(", ")
            val expected = listOf(center, name).distinct().joinToString(", ") + ", ул. Ялта, 17/2А"
            assertEquals(raw, expected, normalizedClosedAddress(raw))
            assertEquals(expected, normalizedClosedAddress(expected))
            if (name != center) assertEquals("$region, $expected", normalizedClosedAddress(expected, forMap = true))
        }
    }

    @Test fun offlineLocalities() {
        val cases = listOf(
            "298520,Республика Крым,Малореченское,ул. Садовая, 17" to "Алушта, Малореченское, ул. Садовая, 17",
            "г.Алушта, с. МАЛОРЕЧЕНСКОЕ ,ул. Садовая,17/2А, корп. 3,стр. 4" to "Алушта, Малореченское, ул. Садовая, 17/2А, корп. 3, стр. 4",
            "Кировский р-н,с. Садовое,ул. Мира,1" to "Кировское, Садовое, ул. Мира, 1",
            "Нижнегорский район,Садовое, ул. Мира,1" to "Нижнегорский, Садовое, ул. Мира, 1",
            "с. Приветное, муниципальный округ Алушта, ул. Мира,1" to "Алушта, Приветное, ул. Мира, 1",
            "298520,Республика Крым,Садовое,ул. Мира,1" to "298520, Республика Крым, Садовое, ул. Мира, 1",
            "298520,Неизвестное,, ул. Ялта,1" to "298520, Неизвестное, ул. Ялта, 1",
            "ул. Алушта,Малореченское,1" to "ул. Алушта, Малореченское, 1",
            "Бахчисарайский район, с. Зелёное,ул. Мира,2" to "Бахчисарай, Зеленое, ул. Мира, 2",
            "г. Севастополь, п. Солнечное,ул. Мира,1" to "Андреевка, Солнечное, ул. Мира, 1",
            "пгт.   Гурзуф, ул. Мира,1" to "Ялта, Гурзуф, ул. Мира, 1",
            "299000,г. Ялта,ул. Мира,1" to "Ялта, ул. Мира, 1",
            "299000,г. Севастополь,ул. Мира,1" to "Севастополь, ул. Мира, 1",
            "299000,г. Алушта,ул. Мира,1" to "Алушта, ул. Мира, 1",
            "299000,г. Джанкой,ул. Мира,1" to "Джанкой, ул. Мира, 1",
            "299000,г. Симферополь,ул. Мира,1" to "Симферополь, ул. Мира, 1",
        )
        for ((raw, expected) in cases) {
            assertEquals(expected, normalizedClosedAddress(raw))
            assertEquals(expected, normalizedClosedAddress(expected))
        }
        val (raw, expected) = cases.first()
        val request = SimpleOneRequest("1", "REQ", address = raw)
        assertEquals(expected, RequestDetailsData(request).address)
        assertTrue(request.searchText.contains("алушта"))
        assertTrue(prepareClosedRequests(listOf(request)).single().searchText.contains("алушта"))
        assertEquals("Крым, $expected", normalizedClosedAddress(expected, forMap = true))
        val url = ru.lumastack.lumawork.domain.route.makeYandexRouteUrl(listOf(raw, "Ялта, Мира, 2"))!!
        assertTrue(java.net.URLDecoder.decode(url, "UTF-8").contains("Крым, $expected"))
    }

    @Test fun `canonical dates do not scan XLSX fallback columns`() {
        var scans = 0
        val fields = object : Map<String, String> by mapOf("Время регистрации" to "27.10.2026 10:00:00") {
            override val entries: Set<Map.Entry<String, String>>
                get() { scans++; return emptySet() }
        }
        val record = SimpleOneRequest("id", "REQ", registeredAt = "2026-10-27 10:00:00",
            resolvedAt = "2026-10-28 12:00:00", tableFields = fields)
        assertEquals("2026-10-27 10:00:00", record.closedRegistrationTime())
        assertEquals("2026-10-28 12:00:00", record.closedCompletionTime())
        assertEquals(0, scans)
    }

    @Test fun `search ignores period and finds old and undated records`() {
        val records = listOf(
            SimpleOneRequest("1", "OLD", resolvedAt = "12.01.2020 12:00", customer = "Иванов"),
            SimpleOneRequest("2", "NEW", resolvedAt = "17.10.2026 12:00", customer = "Петров"),
            SimpleOneRequest("3", "UNDATED", customer = "Иванов"),
        )
        val prepared = prepareClosedRequests(records)
        val period = ClosedRequestsPeriod(LocalDate.of(2026, 10, 17), LocalDate.of(2026, 10, 17))
        assertEquals(setOf("OLD", "UNDATED"), queryClosedRequests(prepared, "Иванов", period).map { it.request.number }.toSet())
        assertEquals(listOf("NEW"), queryClosedRequests(prepared, "", period).map { it.request.number })
    }

    @Test fun `return equipment groups by registration and normal requests by completion`() {
        val request = SimpleOneRequest("1", "R", requestType = "returnEquip", registeredAt = "12.10.2026 12:00", resolvedAt = "17.10.2026 15:00")
        assertEquals(LocalDate.of(2026, 10, 12), prepareClosedRequests(listOf(request)).single().day)
        assertEquals(LocalDate.of(2026, 10, 17), prepareClosedRequests(listOf(request.copy(requestType = "install"))).single().day)
    }

    @Test fun `return equipment falls back to completion and undated records remain searchable`() {
        val request = SimpleOneRequest("1", "RET", requestType = "returnEquip", registeredAt = "invalid",
            tableFields = mapOf("Время выполнения" to "17.10.2026 9:05"))
        val undated = request.copy(sysId = "2", number = "UNDATED", tableFields = emptyMap())
        val items = prepareClosedRequests(listOf(undated, request))
        assertEquals("Выполнена", items.first().timeTitle)
        assertEquals("17.10.2026 09:05", items.first().timeText)
        assertEquals("Время регистрации", items.last().timeTitle)
        assertNull(items.last().date)
        assertEquals(undated, queryClosedRequests(items, "undated", defaultClosedRequestsPeriod(items)).single().request)
    }

    @Test fun `automatic period uses recent days or most recent archived day`() {
        val today = LocalDate.of(2026, 10, 17)
        val old = prepareClosedRequests(listOf(SimpleOneRequest("1", "R", resolvedAt = "12.10.2026 12:00")))
        assertEquals(ClosedRequestsPeriod(today.minusDays(5), today.minusDays(5)), defaultClosedRequestsPeriod(old, today))
        val recent = old + prepareClosedRequests(listOf(SimpleOneRequest("2", "S", resolvedAt = "16.10.2026 12:00")))
        assertEquals(ClosedRequestsPeriod(today.minusDays(1), today), defaultClosedRequestsPeriod(recent, today))
    }

    @Test fun `missing closure code preserves source status instead of inventing refusal`() {
        for ((raw, expected) in listOf("closed" to "Закрыта", "completed" to "Выполнена", "rejected" to "Отклонена",
            "Закрыта" to "Закрыта", "Выполнена" to "Выполнена", "Отклонена" to "Отклонена", "" to "Нет данных")) {
            assertEquals(expected, SimpleOneRequest("id", "REQ", state = raw).closedStatusTitle())
        }
        assertEquals("Выполнена", SimpleOneRequest("id", "REQ", state = "closed", closureCode = "Решено с выездом").closedStatusTitle())
        assertEquals("Отказ", SimpleOneRequest("id", "REQ", closureCode = "Отказ ТСП").closedStatusTitle())
    }

    @Test fun `missing completion uses registration with honest date label and no visit analytics`() {
        val prepared = prepareClosedRequests(listOf(SimpleOneRequest("id", "REQ", state = "completed",
            registeredAt = "2026-10-27 09:39:06")))
        assertEquals(LocalDate.of(2026, 10, 27), prepared.single().day)
        assertEquals("Время регистрации", prepared.single().timeTitle)
        assertEquals("Выполнена", prepared.single().statusText)
        assertEquals(0, buildClosedRequestsAnalytics(prepared).completedCount)
    }

    @Test fun `invalid completion does not hide valid alternative dates`() {
        val item = prepareClosedRequests(listOf(SimpleOneRequest("id", "REQ", requestType = "install",
            resolvedAt = "invalid", completedAt = "2026-10-25 10:00:00", registeredAt = "2026-10-20 10:00:00"))).single()
        assertEquals(LocalDate.of(2026, 10, 25), item.day)
        assertEquals("Выполнена", item.timeTitle)
    }
}
