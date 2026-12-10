package ru.lumastack.lumawork.ui.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import ru.lumastack.lumawork.data.admin.AdminGsmWinterCoefficient
import ru.lumastack.lumawork.data.admin.parseAdminWinterPercent
import ru.lumastack.lumawork.ui.theme.AppButton
import ru.lumastack.lumawork.ui.theme.AppOutlinedButton
import ru.lumastack.lumawork.ui.theme.AppPanel
import ru.lumastack.lumawork.ui.theme.AppTextField

data class AdminGsmWinterUiState(
    val saved: AdminGsmWinterCoefficient? = null,
    val percent: String = "",
    val months: Set<Int> = emptySet(),
    val busy: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
) {
    val draft: AdminGsmWinterCoefficient?
        get() = parseAdminWinterPercent(percent)?.let { AdminGsmWinterCoefficient(it, months.sorted()) }
}

private val monthNames = listOf("Январь", "Февраль", "Март", "Апрель", "Май", "Июнь",
    "Июль", "Август", "Сентябрь", "Октябрь", "Ноябрь", "Декабрь")

@Composable
internal fun AdminGsmWinterCoefficientCard(
    state: AdminGsmWinterUiState,
    canEdit: Boolean,
    offline: Boolean,
    onPercent: (String) -> Unit,
    onMonth: (Int) -> Unit,
    onRetry: () -> Unit,
    onSave: () -> Unit,
) {
    val editable = canEdit && !state.busy && !offline
    val draft = state.draft
    AppPanel {
        Column(Modifier.fillMaxWidth().padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text("Зимний коэффициент", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("Процент к норме и месяцы, в которые он действует по умолчанию",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (offline) Text("Подключись к интернету, чтобы загрузить настройки.")
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            state.notice?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
            if (state.busy) CircularProgressIndicator()
            if (state.saved != null) {
                AppTextField(
                    value = state.percent, onValueChange = onPercent, label = "Надбавка, %",
                    modifier = Modifier.fillMaxWidth(), enabled = editable, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                if (canEdit && draft == null) {
                    Text("От 0 до 100, не больше двух знаков после запятой.", color = MaterialTheme.colorScheme.error)
                }
                monthNames.chunked(2).forEachIndexed { row, names ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        names.forEachIndexed { column, name ->
                            val month = row * 2 + column + 1
                            FilterChip(
                                selected = month in state.months, onClick = { onMonth(month) },
                                label = { Text(name) }, modifier = Modifier.weight(1f), enabled = editable,
                            )
                        }
                    }
                }
                if (canEdit) {
                    AppButton(onClick = onSave, enabled = editable && draft != null && draft != state.saved) { Text("Сохранить") }
                }
            } else if (!offline && !state.busy && state.error != null) {
                AppOutlinedButton(onClick = onRetry) { Text("Повторить") }
            }
        }
    }
}
