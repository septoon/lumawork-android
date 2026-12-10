package ru.lumastack.lumawork.ui.gsm

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import ru.lumastack.lumawork.data.gsm.GsmProfileFailure
import ru.lumastack.lumawork.data.gsm.GsmWinterCoefficient
import ru.lumastack.lumawork.data.gsm.OkHttpGsmProfileApi
import ru.lumastack.lumawork.ui.theme.AppPanel

private class GsmWinterCoefficientState(val month: String) {
    var value by mutableStateOf<GsmWinterCoefficient?>(null)
    var busy by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
}

@Composable
internal fun GsmWinterCoefficientSection(
    api: OkHttpGsmProfileApi,
    owner: String,
    token: String,
    offline: Boolean,
    enabled: Boolean,
): @Composable () -> Unit {
    var month by rememberSaveable(owner) {
        mutableStateOf(YearMonth.now(ZoneId.of("Europe/Simferopol")).toString())
    }
    var retry by remember(owner) { mutableIntStateOf(0) }
    val state = remember(owner, token, month, offline, retry) { GsmWinterCoefficientState(month) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(api, state) {
        if (offline) {
            state.busy = false
            return@LaunchedEffect
        }
        try {
            state.value = api.winterCoefficient(token, YearMonth.parse(state.month))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            state.error = winterCoefficientError(error, saving = false)
        } finally {
            state.busy = false
        }
    }

    fun save(overrideValue: Boolean?) {
        if (!enabled || offline || state.busy || state.value == null) return
        state.busy = true
        scope.launch {
            try {
                state.value = api.setWinterCoefficient(token, YearMonth.parse(state.month), overrideValue)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                state.value = null
                state.error = winterCoefficientError(error, saving = true)
            } finally {
                state.busy = false
            }
        }
    }

    return {
        AppPanel(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Зимний коэффициент", style = MaterialTheme.typography.titleMedium)
                GsmReportMonth(state.month, enabled && !state.busy, "Месяц применения") { month = it }
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                val info = state.value
                when {
                    offline -> Text("Для настройки нужно подключение к интернету.", style = MaterialTheme.typography.bodySmall)
                    state.error != null -> {
                        Text(state.error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        TextButton(enabled = enabled, onClick = { retry++ }) { Text("Повторить") }
                    }
                    info != null -> {
                        val format = remember { NumberFormat.getNumberInstance(Locale.forLanguageTag("ru-RU")) }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(if (info.enabled) "Применяется +${format.format(info.percent)}%" else "Не применяется",
                                    style = MaterialTheme.typography.bodyMedium)
                                Text(if (info.manualOverride == null) "По общему правилу" else "Задано вручную",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(checked = info.enabled, onCheckedChange = { save(it) }, enabled = enabled && !state.busy,
                                modifier = Modifier.semantics { contentDescription = "Зимний коэффициент за выбранный месяц" })
                        }
                        Text("Норма: ${format.format(info.effectiveRate)} л / 100 км", style = MaterialTheme.typography.bodySmall)
                        if (info.manualOverride != null) {
                            TextButton(enabled = enabled && !state.busy, onClick = { save(null) }) {
                                Text("Вернуть автоматический режим")
                            }
                        }
                    }
                    else -> Unit
                }
            }
        }
    }
}

private fun winterCoefficientError(error: Exception, saving: Boolean): String = when {
    error is GsmProfileFailure.Http && error.code in setOf(404, 405, 501) -> "Настройка пока недоступна на сервере."
    error is GsmProfileFailure.Unauthorized || error is GsmProfileFailure.Network -> error.message.orEmpty()
    saving -> "Не удалось подтвердить сохранение. Обновите состояние и проверьте настройку."
    else -> "Не удалось загрузить зимний коэффициент."
}
