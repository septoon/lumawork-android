package ru.lumastack.lumawork.demo

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.lumastack.lumawork.ui.shell.AppDestination
import ru.lumastack.lumawork.ui.shell.AppHeaderSegments
import ru.lumastack.lumawork.ui.theme.AppPanel

/** These screens must never compose hardware controllers or live network probes. */
@Composable
internal fun DemoDestinationPreview(destination: AppDestination, mode: DemoMode): Boolean {
    when (destination) {
        AppDestination.Tools -> DemoTools()
        AppDestination.Network -> DemoNetwork(mode)
        else -> return false
    }
    return true
}

@Composable
private fun DemoNetwork(mode: DemoMode) {
    var section by remember { mutableIntStateOf(0) }
    var transport by remember { mutableStateOf("Wi‑Fi") }
    var measured by remember { mutableStateOf(false) }
    AppHeaderSegments(listOf("Подключение", "Раздача"), section, { section = it })
    DemoColumn("Учебная диагностика · замеры отключены") {
        if (section == 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                listOf("Мобильная", "Wi‑Fi", "Ethernet").forEach {
                    FilterChip(selected = transport == it, onClick = { transport = it }, label = { Text(it) })
                }
            }
            DemoCard("Активное подключение", transport, if (mode == DemoMode.Offline) "Учебное состояние без сети" else "Учебная сеть", "Адрес · 192.0.2.42")
            DemoCard("Доступность интернета", "Учебное состояние · проверка отключена")
            DemoCard("История задержки", "Замеры в демо не выполняются.")
            DemoCard("Скорость интернета", if (measured) "Для результата измерения потребуется физическое устройство и сервис замеров." else "Задержка HTTPS · —\nСкачивание · —\nОтдача · —")
            OutlinedButton(onClick = { measured = true }) { Text("Измерить скорость") }
        } else {
            DemoCard("Ethernet-модем", "Учебное состояние без адаптера")
            DemoCard("Точка доступа Wi‑Fi", "Откройте системные настройки при проверке на устройстве.")
        }
    }
}

@Composable
private fun DemoTools() {
    val tabs = listOf("PAX", "UniTodi P8", "Morefun", "История")
    val models = listOf("D270", "Q25", "S210", "D230")
    val steps = listOf("Комплект", "Ожидание USB", "Ход записи", "Итог", "Восстановление")
    var tab by remember { mutableIntStateOf(0) }
    var model by remember { mutableIntStateOf(0) }
    var step by remember { mutableIntStateOf(0) }
    var operation by remember { mutableStateOf<String?>(null) }
    AppHeaderSegments(tabs, tab, { tab = it; step = 0 })
    DemoColumn("Учебный макет · USB и запись отключены") {
        if (tab == 2 || (tab == 0 && model == 3)) {
            DemoCard(if (tab == 2) "Morefun" else "PAX D230", "Скоро")
        }
        if (tab == 3) {
            DemoCard("История прошивок", "Учебная запись · UniTodi P8", "Привязка к учебной заявке и экспорт доступны только как состояния макета.")
            OutlinedButton(onClick = { operation = "Экспортировать историю" }) { Text("Экспортировать историю") }
        }
        if (tab == 0) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            models.forEachIndexed { index, title -> FilterChip(selected = model == index, onClick = { model = index; step = 0 }, label = { Text(title) }) }
        }
        if (tab == 1 || (tab == 0 && model != 3)) {
            var choose by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { choose = true }) { Text(steps[step]) }
                DropdownMenu(expanded = choose, onDismissRequest = { choose = false }) {
                    steps.forEachIndexed { index, title -> DropdownMenuItem(text = { Text(title) }, onClick = { step = index; choose = false }) }
                }
            }
            val modelName = if (tab == 1) "UniTodi P8" else "PAX " + models[model]
            DemoCard("Терминал", modelName, "Идентификатор · DEMO-USB-001")
            when (step) {
                0 -> DemoCard("Комплект прошивки", if (tab == 1) "Учебное состояние «Встроенный агент проверен»" else "Пример комплекта OS + APP", "Учебное состояние «Комплект проверен»")
                1 -> DemoCard("Подключение", "Учебное состояние «Ожидание терминала»", "Системный запрос USB можно увидеть только с тестовым оборудованием.")
                2 -> DemoCard("Прошивка", "Демонстрация индикатора · 62%")
                3 -> DemoCard("Результат", "Пример состояния «Прошивка записана»", "Реальной записи и загрузки не было.")
                4 -> DemoCard("Восстановление", "Пример состояния «Требуется восстановление»")
            }
            if (step == 2) LinearProgressIndicator(progress = { .62f }, modifier = Modifier.fillMaxWidth())
            val action = when (step) {
                0 -> if (tab == 1) "Download" else "Выбрать операцию"
                3 -> "Терминал загрузился"
                4 -> "Восстановить прошивку"
                else -> "Сбросить процесс"
            }
            OutlinedButton(onClick = { operation = action }) { Text(action) }
            if (step == 4) TextButton(onClick = { operation = "Сбросить процесс" }) { Text("Сбросить процесс") }
        }
    }
    operation?.let { title ->
        AlertDialog(onDismissRequest = { operation = null }, title = { Text(title) },
            text = { Text("Учебное подтверждение. Терминал, USB и файлы прошивки не используются.") },
            confirmButton = { TextButton(onClick = { operation = null }) { Text("Закрыть") } })
    }
}

@Composable
private fun DemoColumn(note: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(note, color = MaterialTheme.colorScheme.primary)
        content()
    }
}

@Composable
private fun DemoCard(title: String, vararg lines: String) {
    AppPanel {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
