package ru.lumastack.lumawork.demo

import java.io.IOException
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import kotlinx.serialization.json.*
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import ru.lumastack.lumawork.data.assistant.*
import ru.lumastack.lumawork.data.feedback.FeedbackMessage
import ru.lumastack.lumawork.data.ftp.FtpDirectoryResponse
import ru.lumastack.lumawork.data.ftp.FtpItem
import ru.lumastack.lumawork.data.ftp.FtpItemType
import ru.lumastack.lumawork.data.gsm.GsmProfile
import ru.lumastack.lumawork.data.gsm.GsmWinterCoefficient
import ru.lumastack.lumawork.data.news.NewsArticle
import ru.lumastack.lumawork.data.news.NewsCover
import ru.lumastack.lumawork.data.news.NewsPage
import ru.lumastack.lumawork.data.news.NewsSummary
import ru.lumastack.lumawork.data.route.GsmDeliverySettings
import ru.lumastack.lumawork.data.route.GsmReportDayMileage
import ru.lumastack.lumawork.domain.analytics.*
import ru.lumastack.lumawork.domain.fuel.*
import ru.lumastack.lumawork.domain.model.AppSession
import ru.lumastack.lumawork.domain.model.AppUser
import ru.lumastack.lumawork.domain.model.UserProfile
import ru.lumastack.lumawork.domain.wiki.WikiArticle
import ru.lumastack.lumawork.domain.wiki.WikiSearchResult

/** All responses terminate inside this process. Unknown paths return a fixture error. */
internal class DemoHttp(private val state: DemoState, private val documents: DemoDocuments) : Interceptor {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val today = state.today.toString()
    private val now = state.today.atTime(12, 0).toInstant(ZoneOffset.UTC).toString()
    private val month = state.month.toString()
    private var profile = UserProfile(
        firstName = "Артём", lastName = "Корнеев", jobTitle = "Старший инженер", departmentTitle = "Учебная группа",
        city = DEMO_CITY, workEmail = DEMO_EMAIL, vehicleModel = DEMO_CAR, vehiclePlate = DEMO_PLATE,
        vehicleColor = "Зелёный", initialMileageKm = DEMO_ODOMETER.toString(), routeWarehouseAddress = WAREHOUSE_ADDRESS, routeHomeAddress = HOME_ADDRESS,
        routeWarehouseHomeRoundTripKm = "24", routeHomeToWarehouseKm = "12", routeWarehouseToHomeKm = "12",
        routeEstimateNonWorkingMileage = true,
    )
    private val demoGsm = GsmProfile(
        vehicleId = "training-car", posProjectId = "training-pos", armProjectId = "training-arm",
        employeeFullName = "Корнеев Артём", employeeShortName = "Корнеев А.", authorizedFullName = "Мастер Демо Учебный",
        employeeJobTitle = "Старший инженер", employeeCompany = "Демо-служба", employeeAddress = HOME_ADDRESS,
        carModel = DEMO_CAR, licensePlate = DEMO_PLATE, fuelNorm = 8.5, fuelType = "АИ-95", fuelTypes = listOf("АИ-95"),
        defaultStartOdometer = DEMO_ODOMETER, reportStartMonth = state.month.minusMonths(3).toString(),
    )
    private var gsm: JsonObject? = null
    private var delivery = GsmDeliverySettings(effectiveEmail = DEMO_EMAIL, time = "18:30", timeZone = "Europe/Moscow")
    private val winter = mutableMapOf<String, Boolean>()
    private val mileage = mutableMapOf<Pair<String, Int>, GsmReportDayMileage>()
    private val routeExclusions = linkedSetOf<String>()
    private val routes = linkedMapOf<Pair<String, String>, JsonObject>().apply {
        listOf(state.today, state.today.minusDays(1), state.today.minusDays(3), state.today.minusDays(5)).forEachIndexed { index, date ->
            listOf("POS", "ARM").forEach { kind ->
                if (index != 2 || kind == "POS") put(date.toString() to kind, fixtureRoute(date.toString(), kind, index))
            }
        }
    }
    private val fuel = (0..7).map { index ->
        val date = state.today.minusDays(index * 3L).toString()
        val record = FuelRecord("training-fuel-$index", date = date, mileage = 84.0 + index * 12,
            liters = 13.5 + index, fuelCost = 795.0 + index * 52, fuelType = "АИ-95", fuelConsumptionRate = 8.5)
        record.id!! to encode(record)
    }.toMap(linkedMapOf())
    private val salary = linkedMapOf(
        "training-pay-1" to json.parseToJsonElement("""{"id":"training-pay-1","date":"$today","amount":42000,"kind":"salary","periodMonth":"$month","comment":"Учебное начисление"}"""),
        "training-pay-2" to json.parseToJsonElement("""{"id":"training-pay-2","date":"$today","amount":18000,"kind":"advance","periodMonth":"$month"}"""),
    )
    private var feedback = FeedbackMessage("training-feedback-1", number = "DEMO-01", title = "Учебное обращение",
        message = "Пример записи для руководства пользователя.", areaCodes = listOf("requests"), createdAt = now, reporterEmail = DEMO_EMAIL)
    private val comments = mutableListOf<JsonElement>()
    private val personal = mutableMapOf<String, List<JsonElement>>()
    private var nextId = 10
    private var workRevision = 0
    private val news = listOf(
        NewsArticle("training-news-1", "Маршруты и отчёты за декабрь", NewsCover("training-cover", "/api/v2/news/training-news-1/cover/training-cover", 1200, 700),
            "## Планирование рабочего дня\n\nПроверьте маршрут и **одометр** перед отправкой учебного отчёта.\n\n[Открыть учебную памятку](https://engineer-demo.invalid/pamyatka)\n\nАдрес памятки: https://engineer-demo.invalid/pamyatka\n\n## Что проверить\n\n- Порядок точек.\n- Оценочный пробег.\n- Норму топлива за выбранный месяц.", now),
        NewsArticle("training-news-2", "Поиск по учебному архиву", null, "Введите номер или адрес в поле поиска по архиву заявок.", now),
        NewsArticle("training-news-3", "Чеки к ГСМ-отчёту", null, "Фискальные и банковские чеки можно прикрепить к выбранному месяцу.", now),
        NewsArticle("training-news-4", "Обновление каталога", null, "Учебная публикация о работе с Вики и поиском инструкций.", now),
    )
    private val wiki = WikiArticle("training-wiki", "PAX Q25. Учебная диагностика подключения", "Терминалы", "$DEMO_ORIGIN/pamyatka",
        hasPdf = true, content = "## Проверка подключения\n\n1. Проверьте питание.\n2. Проверьте кабель передачи данных.\n\nЭтот текст подготовлен для руководства и не является инструкцией по прошивке.")
    private val assistant = AssistantConversation("training-chat", "Проверка кабеля Q25", "Проверьте питание и подключение.", now, now)
    private val replies = listOf(
        AssistantMessage("training-question", "user", "Как проверить подключение PAX Q25?", createdAt = now),
        AssistantMessage("training-answer", "assistant", "**Учебный ответ.** Проверьте питание терминала и кабель передачи данных.",
            attachmentMeta = buildJsonObject { putJsonArray("sources") { add("Учебная инструкция · PAX Q25") } }, createdAt = now),
    )
    private val vehicle = json.parseToJsonElement("""{"id":"training-car","make":"Skoda","model":"Rapid","customName":"$DEMO_CAR","licensePlate":"$DEMO_PLATE","colorName":"Зелёный","year":2016,"isPrimary":true,"showInProfile":true,"currentMileageKm":$DEMO_ODOMETER,"imageUrl":"$DEMO_CAR_URL"}""").jsonObject
    private val vehicleDocs = linkedMapOf("training-car-doc" to vehicleDocument("training-car-doc", "Учебный полис.pdf", "OSAGO"))
    private val vehicles = linkedMapOf("training-car" to vehicle)
    private val maintenance = linkedMapOf("training-maintenance" to json.parseToJsonElement("""{"id":"training-maintenance","vehicleId":"training-car","date":"$today","type":"Обслуживание","procedure":"Замена масла","mileage":212996,"workCost":2000,"totalCost":5500}"""))

    fun user() = AppUser(DEMO_OWNER, DEMO_EMAIL, if (state.admin) "admin" else "user", profile = profile)

    @Synchronized
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != "engineer-demo.invalid") throw IOException("В учебной сборке внешние адреса отключены.")
        return reply(Exchange(request))
    }

    private fun reply(x: Exchange): Response {
        val path = x.path
        return when {
            path == DEMO_CAR_PATH -> documents.car?.let { x.reply(200, it, "image/png") } ?: x.error(404, "Учебное изображение недоступно.")
            path == "/auth/request-code" -> {
                if (x.text("email") == DEMO_EMAIL) x.ok() else x.error(400, "Введите учебный адрес $DEMO_EMAIL.")
            }
            path == "/auth/verify-code" -> {
                if (x.text("email") == DEMO_EMAIL && x.text("code") == DEMO_CODE) x.data(encode(AppSession(DEMO_TOKEN, user())))
                else x.error(400, "Учебный код — $DEMO_CODE.")
            }
            path == "/auth/logout" -> x.ok()
            path == "/api/v2/account/delete" -> x.reply(204, ByteArray(0))
            path == "/me" || path == "/api/v2/profile/route-addresses/sync" -> x.data(wrap("user", encode(user())))
            path == "/api/v2/profile" -> {
                if (x.write) profile = json.decodeFromJsonElement(x.body)
                x.data(wrap("user", encode(user())))
            }
            path == "/api/v2/profile/avatar" -> x.data(wrap("user", encode(user())))
            path.startsWith("/api/v2/gsm/") -> gsm(x)
            path.startsWith("/api/v2/routes") || path == "/api/v2/offices" -> routes(x)
            path.startsWith("/api/v2/news") -> news(x)
            path == "/api/v2/leaderboard-access" -> x.data(encode(LeaderboardCapability(state.ranking, now)))
            path == "/api/v2/leaderboard" -> leaderboard(x)
            path == "/api/v2/work-statistics/me" -> statistics(x)
            path.startsWith("/api/v2/fuel") -> fuel(x)
            path.startsWith("/api/v2/vehicles") || path.startsWith("/api/v2/maintenance") -> auto(x)
            path.startsWith("/api/v2/work-documents") -> workDocuments(x)
            path.startsWith("/api/v2/salary") -> salary(x)
            path.startsWith("/api/v2/feedback") -> feedback(x)
            path.startsWith("/api/v2/wiki") -> wiki(x)
            path.startsWith("/api/v2/assistant") -> assistant(x)
            path.startsWith("/api/v2/ftp/files") -> ftp(x)
            path.startsWith("/api/v2/client-personal-comments") -> comments(x)
            path.startsWith("/api/v2/reference/companies/") -> x.data(wrap("company", json.parseToJsonElement("""{"name":"ООО «Учебная точка»","address":"Учебный павильон"}""")))
            path == "/api/v2/evotor-drivers" -> x.data(json.parseToJsonElement("""{"drivers":{"aisinoURL":"$DEMO_ORIGIN/aisino","paxURL":"$DEMO_ORIGIN/pax"}}"""))
            path.startsWith("/api/v2/personal-state/") || path.startsWith("/api/v2/personal/") -> personal(x)
            path.contains("photo-catalog") -> x.data(json.parseToJsonElement("""{"items":[]}"""))
            path == "/api/v2/notifications/preferences" -> {
                if (x.write) notifications = x.body
                x.data(wrap("preferences", notifications))
            }
            path.startsWith("/api/v2/notifications") -> x.ok()
            path.startsWith("/api/v2/admin") -> x.data(json.parseToJsonElement("""{"users":[],"events":[],"items":[]}"""))
            else -> x.error(404, "Учебный сценарий для этого действия не задан.")
        }
    }

    private fun gsm(x: Exchange): Response = when (x.path.substringAfter("/api/v2/gsm/")) {
        "profile" -> {
            if (x.write) { gsm = x.body; state.emptyGsm = false }
            x.data(buildJsonObject {
                put("profile", if (state.emptyGsm) encode(GsmProfile()) else gsm ?: encode(demoGsm))
                put("availableFuelTypes", encode(listOf("АИ-92", "АИ-95", "ДТ")))
            })
        }
        "projects" -> x.data(json.parseToJsonElement("""{"projects":[{"id":"training-pos","name":"Учебный POS","direction":"POS","budgetCode":"DEMO-POS"},{"id":"training-arm","name":"Учебный АРМ","direction":"ARM","budgetCode":"DEMO-ARM"}]}"""))
        "winter-coefficient" -> {
            val period = YearMonth.parse(x.query("month") ?: x.text("month") ?: month)
            if (x.write) x.body["override"]?.jsonPrimitive?.booleanOrNull?.let { winter[period.toString()] = it } ?: winter.remove(period.toString())
            val configured = winter[period.toString()]
            val months = listOf(11, 12, 1, 2, 3)
            val enabled = configured ?: (period.monthValue in months)
            x.data(encode(GsmWinterCoefficient(period.toString(), 10.0, months, configured, enabled, 8.5, if (enabled) 9.35 else 8.5)))
        }
        "report/start-odometer", "odometer-suggestion" -> x.data(mileageResponse(x.query("month") ?: month))
        "report/daily-mileage" -> {
            val period = x.text("month") ?: month
            val day = x.text("day")?.toIntOrNull() ?: 1
            val key = period to day
            val saved = mileage[key] ?: baselineMileage[day] ?: GsmReportDayMileage(day)
            mileage[key] = saved.copy(
                odometer = if ("odometer" in x.body) x.text("odometer")?.toIntOrNull() else saved.odometer,
                manualTotalKm = if ("manualTotalKm" in x.body) x.text("manualTotalKm")?.toIntOrNull() else saved.manualTotalKm,
            )
            x.data(mileageResponse(period))
        }
        "delivery-settings" -> {
            if (x.write) delivery = delivery.copy(autoEnabled = x.text("autoEnabled")?.toBooleanStrictOrNull() ?: delivery.autoEnabled,
                time = x.text("time") ?: delivery.time, recipientEmail = x.text("recipientEmail")?.let { DEMO_EMAIL })
            x.data(wrap("settings", encode(delivery)))
        }
        "report" -> x.data(json.parseToJsonElement("""{"success":true,"outputFileName":"Учебный ГСМ-отчёт (без отправки)","skipEmail":true,"sent":false}"""))
        else -> x.error(404, "Учебное действие с ГСМ не задано.")
    }

    private val baselineMileage = listOf(
            GsmReportDayMileage(3, totalKm = 48, components = listOf(GsmReportDayMileage.Component("Переезд", 12), GsmReportDayMileage.Component("По одометру", 36))),
            GsmReportDayMileage(4, totalKm = 24, components = listOf(GsmReportDayMileage.Component("День без маршрута", 24))),
            GsmReportDayMileage(8, odometer = DEMO_ODOMETER + 202, totalKm = 61, components = listOf(GsmReportDayMileage.Component("По одометру", 61))),
    ).associateBy { it.day }

    private fun mileageResponse(period: String): JsonObject {
        val base = baselineMileage
        val changes = mileage.filterKeys { it.first == period }.values.associateBy { it.day }
        val days = (base.keys + changes.keys).sorted().mapNotNull { day ->
            val calculated = base[day]
            val saved = changes[day]
            val value = GsmReportDayMileage(day, if (saved != null) saved.odometer else calculated?.odometer,
                manualTotalKm = saved?.manualTotalKm, totalKm = saved?.manualTotalKm?.toLong() ?: calculated?.totalKm,
                components = if (saved?.manualTotalKm != null) listOf(GsmReportDayMileage.Component("Вручную", saved.manualTotalKm.toLong()))
                    else calculated?.components.orEmpty())
            value.takeIf { it.odometer != null || it.totalKm != null }
        }
        return buildJsonObject { put("month", period); put("startOdometer", DEMO_ODOMETER); put("dailyMileage", encode(days)) }
    }

    private fun fixtureRoute(date: String, kind: String, index: Int): JsonObject = buildJsonObject {
        put("date", date); put("workType", kind); put("distanceKm", 42 + index * 3); put("periodStartOdometer", DEMO_ODOMETER)
        put("sent", index > 0); put("startEndpointKind", "warehouse"); put("finishEndpointKind", "home")
        putJsonArray("stops") {
            listOf(WAREHOUSE_ADDRESS, CITY_ADDRESS + "павильон 3", CITY_ADDRESS + "павильон 4", HOME_ADDRESS).forEachIndexed { number, address ->
                add(buildJsonObject { put("address", address); put("id", "training-stop-$number"); if (number in 1..2) put("requestNumber", "DEMO-100$number") })
            }
        }
    }

    private fun routes(x: Exchange): Response {
        if (x.path == "/api/v2/offices") return x.data(json.parseToJsonElement("""{"offices":[{"address":"Учебное отделение 1"},{"address":"Учебное отделение 2"}]}"""))
        if (x.path.endsWith("/exclusions")) return x.data(wrap("excludedDates", encode(routeExclusions.toList())))
        if (x.method == "POST") {
            val date = x.text("date") ?: today
            val type = x.text("workType") ?: "POS"
            routes[date to type] = JsonObject(x.body + ("sent" to JsonPrimitive(true)))
            routeExclusions.remove(date)
            routeExclusions.remove("$date|$type")
            return x.ok()
        }
        if (x.method == "DELETE") {
            val date = x.parts.getOrNull(3) ?: today
            val kind = x.parts.getOrNull(5)
            routes.keys.removeAll { it.first == date && (kind == null || it.second.equals(kind, true)) }
            routeExclusions.add(if (kind == null) date else "$date|$kind")
            return x.ok()
        }
        val from = x.query("from").orEmpty()
        val to = x.query("to") ?: "9999-12-31"
        val kind = x.query("workType")
        return x.data(wrap("records", JsonArray(routes.filterKeys { (date, type) ->
            date in from..to && (kind == null || type.equals(kind, true))
        }.values.toList())))
    }

    private fun news(x: Exchange): Response {
        if (state.mode == DemoMode.Error) return x.error(503, "Учебная ошибка обновления.")
        if ("cover" in x.parts) return x.reply(200, documents.cover, "image/png")
        if (x.parts.size > 3) {
            val article = news.firstOrNull { it.id == x.parts[3] }
            return if (article == null) x.error(404, "Учебная статья не найдена.") else x.data(wrap("item", encode(article)))
        }
        val query = x.query("q")?.trim().orEmpty()
        val offset = x.query("cursor")?.toIntOrNull() ?: 0
        val matches = news.filter { (it.title.orEmpty() + " " + it.text).contains(query, true) }
        val page = matches.drop(offset).take(3).map { NewsSummary(it.id, it.title, it.cover, it.text.take(140), it.publishedAt) }
        val next = (offset + page.size).takeIf { it < matches.size }?.toString()
        return x.data(encode(NewsPage(page, next, query.takeIf(String::isNotEmpty))))
    }

    private fun leaderboard(x: Exchange): Response {
        if (!state.ranking) return x.error(403, "Рейтинг отключён.")
        val period = LeaderboardPeriod.entries.firstOrNull { it.name == x.query("period") } ?: LeaderboardPeriod.all
        val category = LeaderboardCategory.entries.firstOrNull { it.name == x.query("category") } ?: LeaderboardCategory.all
        val cities = listOf(LeaderboardCity.All, LeaderboardCity("demo-city", DEMO_CITY))
        val city = cities.firstOrNull { it.key == x.query("city") } ?: cities.first()
        val users = listOf("Мастер Пример" to 36, "Корнеев Артём" to 32, "Техник Учебный" to 24, "Инженер Без выгрузки" to null)
        val rows = users.mapIndexed { index, (name, value) ->
            val scoped = value?.let { if (period == LeaderboardPeriod.month) it / 2 else it }
            val categories = workCategories.associateWith { scoped?.div(4) ?: 0 }
            val current = index == 1
            LeaderboardEntry(if (current) DEMO_OWNER else "training-rank-$index", name, null, (index + 1).takeIf { value != null },
                if (category == LeaderboardCategory.all) scoped else scoped?.div(4), scoped, categories, value != null,
                now.takeIf { value != null }, now.takeIf { value != null }, current)
        }
        return x.data(encode(LeaderboardResponse(period, category, city, cities, true, "Europe/Moscow", now,
            period.key(Instant.parse(now)), null, null, now, 1, rows.size, rows.count { it.hasData }, rows.size,
            rows.drop(x.query("offset")?.toIntOrNull() ?: 0), rows[1], null)))
    }

    private fun statistics(x: Exchange): Response {
        if (!x.write) return x.data(encode(WorkStatisticsMe(workRevision, workRevision > 0, "training-so-01", now, now, 1)))
        workRevision = (x.text("expectedRevision")?.toIntOrNull() ?: workRevision) + 1
        return x.data(encode(WorkStatisticsReceipt(true, workRevision, x.text("requestId").orEmpty(), x.text("sourceSyncedAt") ?: now, now)))
    }

    private fun fuel(x: Exchange): Response {
        if (x.path.contains("/receipts")) return fuelReceipts(x)
        if (x.path.startsWith("/api/v2/fuel/imports")) return fuelImport(x)
        if (x.method == "GET") {
            if (state.mode == DemoMode.Error) return x.error(503, "Учебная ошибка синхронизации топлива.")
            return x.data(wrap("records", JsonArray(fuel.values.toList())))
        }
        return localRecord(x, fuel)
    }

    private data class ReceiptUpload(val bytes: ByteArray, val document: JsonObject)
    private val receiptUploads = linkedMapOf<String, ReceiptUpload>()
    private val receiptRemoved = linkedSetOf<String>()
    private var importedFuel = false
    private var notifications = JsonObject(emptyMap())

    private fun fuelReceipts(x: Exchange): Response {
        val id = x.parts.getOrNull(if (x.write) 5 else 4).orEmpty()
        return when {
            x.method == "DELETE" -> { receiptUploads.remove(id); receiptRemoved.add(id); x.ok() }
            x.path.endsWith("/receipts") -> {
                val initial = documents.receipts(state).filter { it["id"]?.jsonPrimitive?.content !in (receiptRemoved + receiptUploads.keys) }
                x.data(wrap("receipts", JsonArray(initial + receiptUploads.values.map { it.document })))
            }
            x.method == "GET" -> {
                val uploaded = receiptUploads[id]
                x.reply(200, uploaded?.bytes ?: documents.pdf, uploaded?.document?.get("mimeType")?.jsonPrimitive?.content ?: "application/pdf")
            }
            x.path.endsWith("/chunk") && x.text("totalChunks") == "1" -> {
                val raw = java.util.Base64.getDecoder().decode(x.text("chunkBase64") ?: return x.error(400, "Нет учебного файла."))
                val metadata = buildJsonObject {
                    put("id", id); put("month", x.parts[4]); put("kind", x.text("kind")); put("fileName", x.text("fileName"))
                    put("mimeType", x.text("mimeType")); put("sizeBytes", raw.size); put("createdAt", now); put("updatedAt", now)
                }
                receiptUploads[id] = ReceiptUpload(raw, metadata)
                x.data(buildJsonObject { put("complete", true); put("receipt", metadata) })
            }
            else -> x.error(422, "Выберите небольшой учебный файл.")
        }
    }

    private fun fuelImport(x: Exchange): Response {
        val files = (x.body["files"] as? JsonArray).orEmpty()
        val period = state.month.minusMonths(1)
        val entries = listOf(FuelImportEntry(7, period.atDay(3).toString(), "АИ-95", 13.5, 895.0),
            FuelImportEntry(8, period.atDay(12).toString(), "АИ-95", 16.0, 1060.0))
        val previews = files.mapIndexed { index, value ->
            FuelImportPreviewItem("training-import-$index", value.jsonObject["fileName"]?.jsonPrimitive?.contentOrNull ?: "Учебный ГСМ.xlsx",
                "%064x".format(index+1), if (importedFuel || index > 0) FuelImportStatus.Replaceable else FuelImportStatus.Ready,
                period.toString(), entries, listOf(FuelImportTypeTotal("АИ-95", 29.5, 1955.0)), 29.5, 1955.0, 388.0, DEMO_CAR, 8.5,
                worksheets = listOf("ПЛ-ТК", "СЗ-ТК", "Отчет по ТК"), existingImportId = "training-import-previous".takeIf { importedFuel || index > 0 })
        }
        if (x.path.endsWith("/preview")) return x.data(wrap("items", encode(previews)))
        importedFuel = true
        entries.forEach { entry ->
            val id = "training-imported-" + entry.row
            fuel[id] = encode(FuelRecord(id, date = requireNotNull(entry.date), liters = entry.liters, fuelCost = entry.cost,
                fuelType = entry.fuelType, source = "XLSX_IMPORT"))
        }
        return x.data(encode(FuelImportCommitResponse(1, 0, entries.size, 29.5, 1955.0,
            previews.map { FuelImportCommitResult(it.fileName, period.toString(), "imported", "Учебные записи сохранены.", entries.size) })))
    }

    private fun auto(x: Exchange): Response {
        if (x.path.contains("/documents")) {
            val id = x.parts.getOrNull(5) ?: "training-car-doc"
            if (x.method == "DELETE") { vehicleDocs.remove(id); return x.ok() }
            if (x.method == "GET" && x.parts.size >= 6) return x.reply(200, documents.pdf, "application/pdf")
            val savedId = x.text("documentId") ?: "training-car-doc-" + nextId++
            val doc = vehicleDocument(savedId, x.text("fileName") ?: "Учебный полис.pdf", x.text("kind") ?: "OSAGO")
            vehicleDocs[savedId] = doc
            return x.data(buildJsonObject { put("document", doc); put("complete", true) })
        }
        if (x.path.contains("/maintenance")) {
            if (x.method == "GET") return x.data(wrap("records", JsonArray(maintenance.values.toList())))
            return localRecord(x, maintenance)
        }
        val id = x.parts.getOrNull(3) ?: "training-car-" + nextId++
        if (x.method == "DELETE") { vehicles.remove(id); return x.ok() }
        if (x.method == "GET") return x.data(wrap("vehicles", JsonArray(vehicles.map { (key, value) ->
            if (key == "training-car") JsonObject(value + ("documents" to JsonArray(vehicleDocs.values.toList()))) else value
        })))
        val saved = JsonObject(x.body + ("id" to JsonPrimitive(id)))
        vehicles[id] = saved
        return x.data(wrap("vehicle", saved))
    }

    private fun vehicleDocument(id: String, fileName: String, kind: String): JsonObject = buildJsonObject {
        put("id", id); put("kind", kind); put("fileName", fileName)
        put("mimeType", "application/pdf"); put("createdAt", now); put("sizeBytes", documents.pdf.size)
    }

    private fun workDocuments(x: Exchange): Response {
        val doc = documents.document("training-work-doc", "Учебный пропуск")
        if (x.path.endsWith("/content") || x.path.endsWith("/download")) return x.reply(200, documents.pdf, "application/pdf")
        if (x.method == "DELETE") return x.ok()
        return x.data(buildJsonObject { put("documents", JsonArray(listOf(doc))); put("document", doc); put("complete", true) })
    }

    private fun salary(x: Exchange): Response {
        if (x.path.contains("/documents")) {
            if (x.method == "DELETE") return x.ok()
            if (x.parts.size > 4 && x.method == "GET") return x.reply(200, documents.pdf, "application/pdf")
            val document = JsonObject(documents.document("training-salary-doc", "Учебный расчётный листок") + ("month" to JsonPrimitive(month)))
            return x.data(buildJsonObject { put("documents", JsonArray(listOf(document))); put("document", document); put("complete", true) })
        }
        if (x.method == "GET") return x.data(wrap("records", JsonArray(salary.values.toList())))
        return localRecord(x, salary)
    }

    private fun feedback(x: Exchange): Response {
        if (x.method == "GET") return x.data(wrap("messages", encode(listOf(feedback))))
        if (x.path.endsWith("/additions")) {
            val addition = ru.lumastack.lumawork.data.feedback.FeedbackAddition("training-add-" + nextId++, x.text("text").orEmpty(), now)
            feedback = feedback.copy(additions = feedback.additions + addition)
        } else if (x.path == "/api/v2/feedback") {
            feedback = feedback.copy(title = x.text("title") ?: feedback.title, message = x.text("message") ?: feedback.message)
        }
        return x.data(wrap("message", encode(feedback)))
    }

    private fun wiki(x: Exchange): Response = when (x.parts.getOrNull(3)) {
        "health" -> x.data(json.parseToJsonElement("""{"snapshotId":"training-catalog","updatedAt":"$now"}"""))
        "search" -> {
            val q = x.query("q").orEmpty()
            val found = q.equals("инструкция", true) || (wiki.title + wiki.content).contains(q, true)
            x.data(wrap("results", encode(if (found) listOf(WikiSearchResult(wiki.id, wiki.title, wiki.section, wiki.sourceUrl,
                100, "Учебная инструкция. Проверка подключения.", hasPdf = true)) else emptyList())))
        }
        "article" -> x.data(encode(wiki))
        "pdf" -> x.reply(200, documents.pdf, "application/pdf")
        else -> x.error(404, "Нет учебной статьи.")
    }

    private fun assistant(x: Exchange): Response = when {
        x.path.endsWith("/conversations") -> x.data(encode(AssistantConversationPage(listOf(assistant))))
        x.path.endsWith("/messages") -> x.data(encode(AssistantMessagePage(replies)))
        x.path.endsWith("/stream") -> x.error(404, "В учебной сборке потоковая доставка отключена.")
        x.path.endsWith("/runs") -> x.data(encode(AssistantResponse("answer", replies.last().content,
            sources = listOf("Учебная инструкция · PAX Q25"))))
        else -> x.ok()
    }

    private fun ftp(x: Exchange): Response {
        val path = x.query("path") ?: "/"
        val parent = path.trimEnd('/')
        val file = FtpItem("Учебная памятка.pdf", "$parent/Учебная памятка.pdf", FtpItemType.File, documents.pdf.size.toLong(), "1 КБ", now)
        val items = if (parent.isEmpty()) listOf(FtpItem("Демо", "/Демо", FtpItemType.Directory), file) else listOf(file)
        return x.data(encode(FtpDirectoryResponse(path, items)))
    }

    private fun comments(x: Exchange): Response {
        if (x.method == "GET") return x.data(wrap("comments", JsonArray(comments.toList())))
        val id = x.text("id") ?: "training-comment-" + nextId++
        val normalized = x.text("displayTIN").orEmpty().filter(Char::isDigit)
        val saved = JsonObject(x.body + buildJsonObject {
            put("id", id); put("updatedAt", now); put("normalizedTIN", normalized); put("authorShortName", "Корнеев А.")
        })
        comments.removeAll { it.jsonObject["id"]?.jsonPrimitive?.content == id }
        comments.add(saved)
        return x.data(wrap("comment", saved))
    }

    private fun personal(x: Exchange): Response {
        val key = x.parts.getOrNull(3) ?: return x.error(404, "Учебный список отсутствует.")
        val entries = ((x.body["seed"] as? JsonArray).orEmpty() + (x.body["changes"] as? JsonArray).orEmpty())
        val merged = (personal[key].orEmpty() + entries).associateBy { it.jsonObject["key"]?.jsonPrimitive?.contentOrNull }.values.toList()
        personal[key] = merged
        return x.data(wrap("entries", JsonArray(merged)))
    }

    private fun localRecord(x: Exchange, records: MutableMap<String, JsonElement>, envelope: String? = null): Response {
        val id = x.parts.getOrNull(3) ?: "training-local-" + nextId++
        if (x.method == "DELETE") { records.remove(id); return x.ok() }
        val saved = JsonObject(x.body + ("id" to JsonPrimitive(id)))
        records[id] = saved
        return x.data(if (envelope == null) saved else wrap(envelope, saved))
    }

    private inline fun <reified T> encode(value: T): JsonElement = json.encodeToJsonElement(value)
    private fun wrap(key: String, value: JsonElement) = JsonObject(mapOf(key to value))

    private inner class Exchange(val request: Request) {
        val path = request.url.encodedPath
        val parts = request.url.pathSegments
        val method = request.method
        val write = method in listOf("POST", "PUT", "PATCH")
        val body: JsonObject by lazy {
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            runCatching { json.parseToJsonElement(buffer.readUtf8()).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        }
        fun query(key: String) = request.url.queryParameter(key)
        fun text(key: String) = (body[key] as? JsonPrimitive)?.contentOrNull
        fun ok() = data(JsonObject(emptyMap()))
        fun error(code: Int, message: String) = data(buildJsonObject { put("message", message) }, code)
        fun data(body: JsonElement, code: Int = 200) = reply(code, body.toString().encodeToByteArray())
        fun reply(code: Int, bytes: ByteArray, media: String = "application/json") = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message(if (code < 400) "Local fixture" else "Fixture unavailable")
            .body(bytes.toResponseBody(media.toMediaType())).build()
    }
}
