package ru.lumastack.lumawork.demo

import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.delay
import ru.lumastack.lumawork.data.simpleone.ClosedRequestsXlsxExport
import ru.lumastack.lumawork.data.simpleone.GroupClosedRequestsPage
import ru.lumastack.lumawork.data.simpleone.SimpleOneApi
import ru.lumastack.lumawork.data.simpleone.SimpleOneFailure
import ru.lumastack.lumawork.domain.analytics.RankingDateContext
import ru.lumastack.lumawork.domain.analytics.RankingDates
import ru.lumastack.lumawork.domain.backpack.BackpackItem
import ru.lumastack.lumawork.domain.backpack.OfficeEquipmentItem
import ru.lumastack.lumawork.domain.coordination.CoordinationRegion
import ru.lumastack.lumawork.domain.employees.Employee
import ru.lumastack.lumawork.domain.employees.EmployeeAddress
import ru.lumastack.lumawork.domain.employees.EmployeeField
import ru.lumastack.lumawork.domain.employees.EmployeeSection
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequestSource
import ru.lumastack.lumawork.domain.simpleone.SimpleOneUser
import ru.lumastack.lumawork.domain.timereport.TimeReportEntry
import ru.lumastack.lumawork.domain.workschedule.WorkSchedule
import ru.lumastack.lumawork.domain.workschedule.WorkScheduleDailyTotal
import ru.lumastack.lumawork.domain.workschedule.WorkScheduleDayValue
import ru.lumastack.lumawork.domain.workschedule.WorkScheduleEmployee
import ru.lumastack.lumawork.domain.workschedule.WorkScheduleJournal

internal const val DEMO_EMAIL = "demo@example.invalid"
internal const val DEMO_CODE = "000000"
internal const val DEMO_OWNER = "training-engineer"
internal const val DEMO_SO_LOGIN = "demo-fixture"
internal const val DEMO_SO_PASSWORD = "demo-fixture-only"
internal const val DEMO_TOKEN = "demo-local-placeholder"
internal const val DEMO_ORIGIN = "https://engineer-demo.invalid"
internal const val DEMO_CITY = "Ярославль"
internal const val CITY_ADDRESS = "Учебный квартал, "
internal const val HOME_ADDRESS = CITY_ADDRESS + "дом 1"
internal const val WAREHOUSE_ADDRESS = CITY_ADDRESS + "склад 2"
internal const val DEMO_CAR = "Skoda Rapid"
internal const val DEMO_PLATE = "А000АА 00"
internal const val DEMO_ODOMETER = 100_000
internal const val DEMO_CAR_ASSET = "training-skoda-rapid.png"
internal const val DEMO_CAR_PATH = "/assets/" + DEMO_CAR_ASSET
internal const val DEMO_CAR_URL = DEMO_ORIGIN + DEMO_CAR_PATH
internal const val DEMO_TERMINAL = "900001"

internal enum class DemoMode(val label: String) {
    Normal("Обычный"),
    Loading("Медленная загрузка"),
    Fallback("XLSX → список заявок"),
    Error("Ошибка обновления"),
    Offline("Сохранённые данные без сети"),
}

internal class DemoState(val today: LocalDate = LocalDate.now()) {
    val month: YearMonth = YearMonth.from(today)
    @Volatile var mode = DemoMode.Normal
    @Volatile var fallbackRun = 0
    @Volatile var admin = false
    @Volatile var ranking = true
    @Volatile var emptyGsm = false

    suspend fun requestsDelay() {
        delay(if (mode == DemoMode.Loading) 8_000 else 350)
        if (mode == DemoMode.Error || mode == DemoMode.Offline) {
            throw SimpleOneFailure.Http(503, "Учебная ошибка загрузки. Повторите попытку.")
        }
    }
}

internal class DemoSimpleOne(private val state: DemoState) : SimpleOneApi {
    private val user = SimpleOneUser("training-so-01", DEMO_SO_LOGIN, "Демо", "Инженер")
    private val city = EmployeeAddress("training-location", DEMO_CITY, "Учебный регион")
    private val people = listOf("Инженер Демо", "Техник Учебный", "Мастер Пример").mapIndexed { index, name ->
        Employee("training-person-$index", displayName = name, login = "study${index + 1}", email = "study${index + 1}@example.invalid",
            position = "Сервисный инженер", department = "Учебная группа", company = "Демо-служба", address = city,
            detailSections = listOf(EmployeeSection("work", "Работа", listOf(EmployeeField("team", "Отдел", "Учебная группа")))))
    }

    val active = (1..7).map { request(it, state.today, closed = false) }
    val closed = (1..48).map { index ->
        val daysAgo = when {
            index <= 5 -> 0L
            index <= 10 -> 1L
            else -> (index * 2L) - 17
        }
        request(index + 100, state.today.minusDays(daysAgo), closed = true)
    }

    private fun request(index: Int, date: LocalDate, closed: Boolean): SimpleOneRequest {
        val type = when (index % 8) {
            0 -> "Возврат ТО"
            1 -> "Установка"
            2 -> "Замена"
            3 -> "Диагностика"
            4 -> "Экспертиза"
            5 -> "Установка"
            else -> "Ремонт"
        }
        val time = "$date 10:${(index % 60).toString().padStart(2, '0')}:00"
        val terminal = if (index in 1..2 || index in 101..113) DEMO_TERMINAL else (900_100 + index).toString()
        val installType = when (index % 4) {
            1 -> "fiscal_pos"
            2 -> "intel_pin"
            3 -> "portable_pos"
            else -> "stationary_pos"
        }
        val label = if (closed) "Закрыта" else listOf("Назначена", "В работе", "Ожидание")[index % 3]
        return SimpleOneRequest(
            sysId = "training-request-$index",
            number = "DEMO-${(1000 + index)}",
            source = if (closed) SimpleOneRequestSource.Closed else SimpleOneRequestSource.Active,
            registeredAt = time, state = label, stateRaw = if (closed) "closed" else label, multicardState = label,
            shortDescription = "$type · учебная точка ${index % 9 + 1}",
            assignmentGroup = "Учебная группа", initiator = "Диспетчер Демо", priority = if (index % 4 == 0) "Высокий" else "Средний",
            requestType = type, address = CITY_ADDRESS + "павильон ${index % 9 + 3}", customer = "ООО «Учебная точка»",
            deadline = "$date 17:30:00", resolvedAt = if (closed) time else "", completedAt = if (closed) time else "",
            closedAt = if (closed) time else "", assignedUser = if (!closed && index == 7) "" else people[index % people.size].fullName,
            assignedUserId = if (!closed && index == 7) "" else people[index % people.size].sysId,
            terminalModel = listOf("PAX D270", "PAX Q25", "UniTodi P8")[index % 3], terminalId = terminal,
            contactPerson = "Контакт Демо", engineerComment = "Данные сгенерированы для руководства.",
            closureCode = if (!closed) "" else if (index % 6 == 0) "Решено без выезда" else "Решено с выездом",
            resolution = if (closed) "Учебная проверка завершена." else "",
            description = "Синтетическая заявка. Проверить параметры в учебной карточке.",
            tableFields = mapOf("ИНН ТСП" to "0000000000", "Тип устанавливаемого ТО" to installType,
                "Серийный номер" to "DEMO-SN-$index", "Адрес ТСП" to CITY_ADDRESS + "павильон ${index % 9 + 3}"),
            sysUpdatedAt = "$date 12:15:00",
            rankingDates = if (closed) RankingDates(RankingDateContext.MoscowDisplay, completedAt = time) else null,
        )
    }

    override suspend fun login(username: String, password: String): String {
        if (username != DEMO_SO_LOGIN || password != DEMO_SO_PASSWORD) {
            throw SimpleOneFailure.Http(400, "Используйте учебные логин и пароль «ucheba».")
        }
        return "training-so-token"
    }

    override suspend fun currentUser(authKey: String) =
        if (state.mode == DemoMode.Fallback) user.copy(sysId = "training-so-fallback-" + state.fallbackRun) else user
    override suspend fun activeRequests(userId: String, authKey: String) = active.also { state.requestsDelay() }
    override suspend fun closedRequests(userId: String, authKey: String): List<SimpleOneRequest> {
        state.requestsDelay()
        if (state.mode == DemoMode.Fallback) delay(4_000)
        return closed
    }
    override suspend fun exportClosedRequests(userId: String, authKey: String): ByteArray {
        state.requestsDelay()
        if (state.mode == DemoMode.Fallback) {
            delay(3_000)
            throw SimpleOneFailure.Http(503, "Учебная XLSX-выгрузка недоступна.")
        }
        return ClosedRequestsXlsxExport.create(closed)
    }
    override suspend fun requestDetails(request: SimpleOneRequest, authKey: String) =
        closed.firstOrNull { it.number == request.number } ?: active.firstOrNull { it.number == request.number } ?: request
    override suspend fun terminalHistory(terminalId: String, authKey: String) =
        closed.filter { it.terminalId == terminalId }.also { state.requestsDelay() }
    override suspend fun coordinationRequests(region: CoordinationRegion, authKey: String) = active
    override suspend fun returnEquipmentRequests(userId: String, authKey: String) =
        listOf(active.last().copy(requestType = "Возврат ТО", assignedUser = user.displayName, assignedUserId = user.sysId))
    override suspend fun groupClosedRequestsPage(region: CoordinationRegion, page: Int, authKey: String, perPage: Int, newestFirst: Boolean) =
        GroupClosedRequestsPage(if (page <= 1) closed else emptyList(), closed.size, false)

    override suspend fun timeReportEntries(authKey: String) = (1..7).map { index ->
        val date = "${state.today.minusDays(index.toLong() - 1)} 11:00:00"
        TimeReportEntry(if (index % 2 == 0) "Дорога" else "ТО терминала", state.month.toString(), date,
            workMinutes = 55 + index * 10, travelMinutes = 30 * index, notes = "Учебный выезд",
            executor = user.displayName, simpleOneRecordId = "training-time-$index", workDate = date)
    }
    override suspend fun exportTimeReport(userId: String, authKey: String): ByteArray = timeWorkbook()

    fun timeWorkbook(): ByteArray = ClosedRequestsXlsxExport.createTable(
        "Трудозатраты",
        listOf("ID", "Активность", "Когда создано", "Дата проведения работ", "Время работ (м)", "Время в дороге (м)", "Исполнитель"),
        (1..3).map { row ->
            val date = state.today.minusDays(row.toLong()).toString() + " 12:00:00"
            listOf("training-import-time-$row", "Учебный выезд", date, date, "55", "40", user.displayName)
        },
    )

    override suspend fun backpackItems(authKey: String) = (1..9).map { index ->
        BackpackItem("training-stock-$index", listOf("PAX D270", "PAX Q25", "Сетевой адаптер")[index % 3],
            "DEMO-SN-${1000 + index}", user.displayName, "${state.today} 09:00:00", quantity = 1)
    }
    override suspend fun officeEquipment(authKey: String) = listOf(
        OfficeEquipmentItem("training-office-1", "Ноутбук учебный", "DEMO-OFFICE-01", model = "Study 14", location = "Учебный склад", owner = user.displayName),
    )

    override suspend fun employeeAddresses(query: String, authKey: String) = listOf(city).filter { it.title.contains(query, true) }
    override suspend fun employees(address: EmployeeAddress, query: String, authKey: String) =
        people.filter { it.fullName.contains(query, true) }.let { it to it.size }
    override suspend fun workScheduleJournals(authKey: String) = (0..2).map {
        val month = state.month.minusMonths(it.toLong())
        WorkScheduleJournal("training-schedule-$month", city.sysId, city.title, month.year, month.monthValue)
    }
    override suspend fun workSchedule(journal: WorkScheduleJournal, authKey: String): WorkSchedule {
        val month = YearMonth.of(journal.year, journal.month)
        val days = (1..month.lengthOfMonth()).map { day -> WorkScheduleDayValue(day, if (month.atDay(day).dayOfWeek.value <= 5) 8.0 else 0.0, true) }
        return WorkSchedule(journal, days.size, people.map { WorkScheduleEmployee(it.sysId, it.fullName, it.login, days.sumOf(WorkScheduleDayValue::hours), days) },
            days.map { WorkScheduleDailyTotal(it.day, if (it.hours > 0) people.size else 0) })
    }
}
