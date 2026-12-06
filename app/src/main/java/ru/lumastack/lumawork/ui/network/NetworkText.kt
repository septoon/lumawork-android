package ru.lumastack.lumawork.ui.network

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import ru.lumastack.lumawork.data.network.EthernetStatus
import ru.lumastack.lumawork.data.network.InternetState
import ru.lumastack.lumawork.data.network.NetworkProperties
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.NetworkTransport
import ru.lumastack.lumawork.data.network.TetheringState
import ru.lumastack.lumawork.data.network.ethernetDiagnostics

private const val Unknown = "Не удалось определить"
private const val Unavailable = "Android не предоставил данные"

internal fun InternetState.label() = when (this) {
    InternetState.Unknown -> "Состояние интернета неизвестно"
    InternetState.Disconnected -> "Нет подключения к интернету"
    InternetState.Unvalidated -> "Доступ к интернету не подтверждён"
    InternetState.CaptivePortal -> "Для доступа к интернету требуется вход"
    InternetState.Validated -> "Интернет подключён"
}

internal fun NetworkTransport.label() = when (this) {
    NetworkTransport.Cellular -> "Мобильная сеть"
    NetworkTransport.Wifi -> "Wi-Fi"
    NetworkTransport.Ethernet -> "Ethernet"
    NetworkTransport.Vpn -> "VPN"
    NetworkTransport.Other -> "Другое подключение"
}

internal fun EthernetStatus.label() = when (this) {
    EthernetStatus.Active -> "Раздача активна"
    EthernetStatus.Inactive -> "Раздача отключена"
    EthernetStatus.AwaitingAdapter -> "Ожидаем адаптер"
    EthernetStatus.CableDisconnected -> "Ethernet-кабель отключён"
    EthernetStatus.NoInternet -> "Нет доступа к интернету"
    EthernetStatus.Blocked -> "Раздача ограничена Android"
    EthernetStatus.UnsupportedUsb -> "USB-адаптер может не работать"
    EthernetStatus.Unknown -> "Состояние раздачи неизвестно"
}

internal fun NetworkSnapshot.tetheringActionLabel(): String = when {
    tetheringRestricted -> "Открыть настройки Android"
    tethering is TetheringState.Active -> "Остановить раздачу в настройках"
    else -> "Раздать интернет по кабелю"
}

internal fun NetworkSnapshot.cableLabel(): String = when (carrier) {
    true -> "Подключён"
    false -> "Связи по кабелю нет"
    null -> if (ethernetStatus == EthernetStatus.AwaitingAdapter) "Сначала подключите USB-C → Ethernet"
        else "Связь по кабелю пока не подтверждена"
}

internal fun NetworkSnapshot.statusExplanation() = when {
    device == null -> "Получаем данные от Android."
    else -> when (ethernetStatus) {
        EthernetStatus.Active -> "Система включила раздачу через Ethernet. Проверьте интернет на подключённом оборудовании."
        EthernetStatus.Inactive -> "Для включения нужен системный переключатель «Ethernet-модем»."
        EthernetStatus.AwaitingAdapter -> "Подключите USB-C → Ethernet и вставьте кабель в оба устройства."
        EthernetStatus.CableDisconnected -> "Ethernet-линк отсутствует. Проверьте кабель и питание второго устройства."
        EthernetStatus.NoInternet -> "Включите мобильные данные или подключитесь к Wi-Fi. Источник для раздачи выбирает Android."
        EthernetStatus.Blocked -> "Политика устройства запрещает настраивать общий доступ к интернету."
        EthernetStatus.UnsupportedUsb -> "Android не сообщает о поддержке USB-аксессуаров на этом устройстве."
        EthernetStatus.Unknown -> "Проверьте переключатель «Ethernet-модем» в настройках Android. Наличие переключателя зависит от прошивки."
    }
}

internal fun NetworkSnapshot.adapterLabel(): String = when {
    usbAdapters == null -> Unknown
    usbAdapters.isEmpty() -> "Не обнаружен"
    else -> usbAdapters.joinToString { it.name ?: it.chipset ?: "Подключён" }
}

internal fun NetworkSnapshot.settingsPath(): String = when (device?.manufacturer?.lowercase()) {
    "samsung" -> "Настройки → Подключения → Мобильная точка доступа и модем → Ethernet-модем."
    "xiaomi", "redmi", "poco" -> "Настройки → Точка доступа Wi-Fi → Ethernet-модем. В некоторых версиях MIUI и HyperOS «Точка доступа» находится в разделе «Подключение и общий доступ»."
    "huawei", "honor" -> "В настройках найдите «Режим модема» или «Личная точка доступа». Ищите переключатель Ethernet при подключённом адаптере."
    else -> "Настройки → Сеть и интернет → Точка доступа и модем → Ethernet-модем."
}

internal data class NetworkDetailGroup(val title: String, val fields: List<Pair<String, String>>)

internal fun NetworkSnapshot.detailGroups(context: Context? = null): List<NetworkDetailGroup> = buildList {
    add(NetworkDetailGroup("Подключение", listOf(
        "Источник раздачи" to "Android не показывает выбранный источник. Доступность раздачи через Wi-Fi зависит от устройства.",
        "Доступные интерфейсы" to interfaces.joinToString().ifEmpty { Unavailable },
        "DHCP Ethernet" to Unavailable,
        "Подключённые устройства" to Unavailable,
        "Продолжительность раздачи" to (observedTetheringStart?.let {
            DateUtils.formatElapsedTime(((SystemClock.elapsedRealtime() - it) / 1_000).coerceAtLeast(0)) + " по наблюдению приложения"
        } ?: Unavailable),
    )))
    usbAdapters.orEmpty().forEach { adapter ->
        add(NetworkDetailGroup(adapter.name ?: "USB Ethernet-адаптер", listOf(
            "Чипсет" to (adapter.chipset ?: Unknown),
            "Интерфейс адаптера" to adapter.interfaceNames.joinToString().ifEmpty { Unknown },
        )))
    }
    ethernet.forEach { link ->
        add(NetworkDetailGroup("Ethernet · ${link.name}", listOf(
            "Кабель" to when (link.carrier) { true -> "Подключён"; false -> "Линк отсутствует"; null -> Unknown },
            "Скорость Ethernet" to (link.speedMbps?.let { "$it Мбит/с" } ?: Unavailable),
        ) + link.properties.fields() + listOf(
            "Получено интерфейсом" to trafficLabel(context, link.receivedBytes),
            "Передано интерфейсом" to trafficLabel(context, link.sentBytes),
        )))
    }
    if (transport != null) add(NetworkDetailGroup("Активная сеть Android", defaultProperties.fields()))
    device?.let { info ->
        add(NetworkDetailGroup("Совместимость", listOf(
            "Устройство" to "${info.manufacturer} ${info.model}",
            "Android" to info.androidVersion,
            "USB Host / OTG" to when (usbHost) { true -> "Поддерживается"; false -> "Не заявлен"; null -> Unknown },
            "Чтение состояния сети" to if (info.networkStatePermission) "Разрешено" else "Ограничено системой",
            "Управление раздачей" to if (tetheringRestricted) "Заблокировано политикой устройства" else "Ручное включение и остановка в настройках",
            "Поддержка Ethernet-раздачи" to when {
                tethering is TetheringState.Active -> "Подтверждена системой"
                tetheringRestricted -> "Ограничена политикой устройства"
                else -> "Пока не подтверждена"
            },
        )))
    }
}

private fun NetworkProperties.fields(): List<Pair<String, String>> = listOf(
    "IP-адрес" to addresses.joinToString { "${it.address}/${it.prefixLength}" }.ifEmpty { Unavailable },
    "Маска подсети IPv4" to addresses.filter { it.ipv4 }.mapNotNull { ipv4Mask(it.prefixLength) }
        .distinct().joinToString().ifEmpty { Unavailable },
    "Шлюз" to gateways.joinToString().ifEmpty { Unavailable },
    "DNS" to dnsServers.joinToString().ifEmpty { Unavailable },
)

private fun ipv4Mask(prefix: Int): String? {
    if (prefix !in 0..32) return null
    val mask = if (prefix == 0) 0 else -1 shl (32 - prefix)
    return listOf(24, 16, 8, 0).joinToString(".") { shift -> ((mask ushr shift) and 0xFF).toString() }
}

private fun trafficLabel(context: Context?, bytes: Long?): String =
    if (bytes == null) Unavailable else if (context == null) "$bytes байт" else Formatter.formatShortFileSize(context, bytes)

internal fun copyNetworkInfo(context: Context, snapshot: NetworkSnapshot): Boolean = runCatching {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
    val report = buildString {
        appendLine("Ethernet-модем")
        appendLine(snapshot.ethernetStatus.label())
        appendLine("Интернет на Android — ${snapshot.internet.label()}")
        snapshot.transport?.let { appendLine("Активное подключение — ${it.label()}") }
        snapshot.device?.let { appendLine("Уровень API Android — ${it.apiLevel}") }
        snapshot.usbAdapters.orEmpty().forEach { appendLine("Идентификатор USB-адаптера — ${it.vendorProduct}") }
        snapshot.detailGroups().forEach { group ->
            appendLine()
            appendLine(group.title)
            group.fields.forEach { (label, value) -> appendLine("$label — $value") }
        }
        appendLine()
        appendLine("Диагностика")
        snapshot.ethernetDiagnostics().forEach { appendLine("${it.title} — ${it.explanation}") }
    }
    val clip = ClipData.newPlainText("Сетевая информация", report.trimEnd())
    if (Build.VERSION.SDK_INT >= 33) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    clipboard.setPrimaryClip(clip)
    true
}.getOrDefault(false)
