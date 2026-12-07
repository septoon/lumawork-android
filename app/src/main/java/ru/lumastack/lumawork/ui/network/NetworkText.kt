package ru.lumastack.lumawork.ui.network

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.text.format.DateUtils
import android.text.format.Formatter
import ru.lumastack.lumawork.data.network.EthernetStatus
import ru.lumastack.lumawork.data.network.InternetState
import ru.lumastack.lumawork.data.network.NetworkConnection
import ru.lumastack.lumawork.data.network.NetworkProperties
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.NetworkTransport
import ru.lumastack.lumawork.data.network.TetheringState
import ru.lumastack.lumawork.data.network.WifiConnectionDetails
import ru.lumastack.lumawork.data.network.WifiSignal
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
    NetworkTransport.Wifi -> "Wi‑Fi"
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

internal fun NetworkSnapshot.diagnosticTransport(selection: NetworkTransport?): NetworkTransport =
    selection ?: when (activeRoute?.transport) {
        NetworkTransport.Cellular -> NetworkTransport.Cellular
        NetworkTransport.Ethernet -> NetworkTransport.Ethernet
        else -> NetworkTransport.Wifi
    }

internal fun NetworkSnapshot.connectionsForDisplay(transport: NetworkTransport): List<NetworkConnection> {
    val unavailableEthernet = (tethering as? TetheringState.Active)?.interfaces.orEmpty() +
        ethernet.filter { it.carrier == false }.map { it.name }
    val matching = connections.filter { it.transport == transport &&
        (transport != NetworkTransport.Ethernet || it.interfaceName !in unavailableEthernet) }
    val defaultLink = activeRoute?.takeIf { it.transport == transport && it.interfaceName !in unavailableEthernet }
        ?.let { listOf(NetworkConnection(transport, it.interfaceName, internet, defaultProperties)) }.orEmpty()
    val current = matching.ifEmpty { defaultLink }
    if (transport != NetworkTransport.Ethernet) return current

    return current + ethernetClients.filter { link -> current.none { it.interfaceName == link.name } }.map { link ->
        NetworkConnection(transport, link.name, InternetState.Unknown, link.clientProperties ?: NetworkProperties(),
            link.speedMbps, link.macAddress, observedSinceMillis = link.observedSinceMillis)
    }
}

internal fun NetworkProperties.addressFields(): List<Pair<String, String>> =
    localAddressFields() + addressDetailFields()

internal fun NetworkProperties.localAddressFields(useRouterLabels: Boolean = false): List<Pair<String, String>> = buildList {
    for (ipv4 in listOf(true, false)) {
        val group = addresses.filter { it.ipv4 == ipv4 }
        val version = if (ipv4) "IPv4" else "IPv6"
        if (group.isNotEmpty()) add((if (useRouterLabels) "Локальный $version" else version) to
            group.joinToString("\n") { "${it.address.substringBefore('%')}/${it.prefixLength}" })
    }
    val gatewayLabel = if (useRouterLabels) "Адрес роутера" else "Шлюз"
    if (gateways.isNotEmpty()) add(gatewayLabel to gateways.joinToString("\n") { it.substringBefore('%') })
}

internal fun NetworkProperties.ipv4MaskField(): Pair<String, String>? {
    val masks = addresses.filter { it.ipv4 }.mapNotNull { ipv4Mask(it.prefixLength) }.distinct()
    return masks.takeIf { it.isNotEmpty() }?.let { "Маска IPv4" to it.joinToString("\n") }
}

internal fun NetworkProperties.addressDetailFields(includeMask: Boolean = true): List<Pair<String, String>> = buildList {
    if (includeMask) ipv4MaskField()?.let(::add)
    if (dnsServers.isNotEmpty()) add("DNS" to dnsServers.joinToString("\n") { it.substringBefore('%') })
    dhcpServer?.let { add("DHCP-сервер" to it.substringBefore('%')) }
}

internal fun WifiConnectionDetails.summaryFields(): List<Pair<String, String>> = buildList {
    name?.let { add("Название сети" to it) }
    val standardLabel = when (standard) {
        ScanResult.WIFI_STANDARD_11N -> "Wi‑Fi 4"
        ScanResult.WIFI_STANDARD_11AC -> "Wi‑Fi 5"
        ScanResult.WIFI_STANDARD_11AX -> "Wi‑Fi 6"
        ScanResult.WIFI_STANDARD_11BE -> "Wi‑Fi 7"
        ScanResult.WIFI_STANDARD_11AD -> "Wi‑Fi 60 ГГц"
        else -> null
    }
    standardLabel?.let { add("Стандарт связи" to it) }
    val band = when (frequencyMhz ?: 0) {
        in 2400..2499 -> "2,4 ГГц"
        in 4910..4999 -> "4,9 ГГц"
        in 5000..5895 -> "5 ГГц"
        in 5925..7125 -> "6 ГГц"
        in 57_000..71_000 -> "60 ГГц"
        else -> null
    }
    band?.let { add("Диапазон" to it) }
    channel?.let { add("Канал" to it.toString()) }
    val protection = when (security) {
        WifiInfo.SECURITY_TYPE_OPEN -> "Без пароля и шифрования"
        WifiInfo.SECURITY_TYPE_WEP -> "WEP"
        WifiInfo.SECURITY_TYPE_PSK -> "WPA/WPA2 с паролем"
        WifiInfo.SECURITY_TYPE_SAE -> "WPA3 с паролем"
        WifiInfo.SECURITY_TYPE_EAP -> "Корпоративная WPA/WPA2"
        WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE -> "Корпоративная WPA3"
        WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT -> "Корпоративная WPA3, 192 бит"
        WifiInfo.SECURITY_TYPE_OWE -> "Шифрование без пароля"
        else -> null
    }
    protection?.let { add("Защита сети" to it) }
}

internal fun NetworkConnection.detailFields(): List<Pair<String, String>> = buildList {
    wifi?.accessPoint?.let { add("Адрес точки доступа" to it) }
    wifi?.frequencyMhz?.let { add("Частота" to "$it МГц") }
    wifi?.channelWidth?.let { add("Ширина канала точки доступа" to it.label) }
    wifi?.signalDbm?.let { add("Уровень сигнала Wi‑Fi" to "$it дБм") }
    addAll(properties.addressDetailFields(includeMask = transport != NetworkTransport.Ethernet))
    wifi?.receiveMbps?.let { add("Приём от роутера" to "$it Мбит/с") }
    wifi?.transmitMbps?.let { add("Передача к роутеру" to "$it Мбит/с") }
    if (wifi?.receiveMbps == null && wifi?.transmitMbps == null) {
        speedMbps?.let { speed ->
            val label = if (transport == NetworkTransport.Wifi) "Скорость связи с роутером" else "Скорость связи по кабелю"
            add(label to "$speed Мбит/с")
        }
    }
    macAddress?.let { add("MAC-адрес этого устройства" to it) }
    if (transport == NetworkTransport.Ethernet) {
        properties.mtuBytes?.let { add("Максимальный размер пакета" to "$it байт") }
    }
}

internal enum class AssessmentTone { Positive, Attention, Neutral }

internal data class ConnectionAssessment(
    val title: String,
    val tone: AssessmentTone,
    val description: String? = null,
)

internal fun NetworkConnection.assessment(): ConnectionAssessment? {
    return when (wifi?.signal) {
        WifiSignal.Weak -> ConnectionAssessment("Слабый сигнал Wi‑Fi", AssessmentTone.Attention)
        WifiSignal.Moderate -> ConnectionAssessment("Средний сигнал Wi‑Fi", AssessmentTone.Neutral)
        WifiSignal.Strong -> ConnectionAssessment("Сильный сигнал Wi‑Fi", AssessmentTone.Positive)
        null -> if (transport == NetworkTransport.Ethernet && observedSinceMillis != null) {
            ConnectionAssessment("Проводное подключение обнаружено", AssessmentTone.Neutral,
                "Android видит Ethernet-подключение.")
        } else null
    }
}

internal fun NetworkSnapshot.detailGroups(context: Context? = null): List<NetworkDetailGroup> = buildList {
    add(NetworkDetailGroup("Подключение", listOf(
        "Источник раздачи" to "Android не показывает выбранный источник. Доступность раздачи через Wi-Fi зависит от устройства.",
        "Продолжительность раздачи" to (observedTetheringStart?.let {
            DateUtils.formatElapsedTime(((SystemClock.elapsedRealtime() - it) / 1_000).coerceAtLeast(0)) + " по наблюдению приложения"
        } ?: Unavailable),
    )))
    usbAdapters.orEmpty().forEach { adapter ->
        add(NetworkDetailGroup(adapter.name ?: "USB Ethernet-адаптер", listOf(
            "Чипсет" to (adapter.chipset ?: Unknown),
        )))
    }
    ethernet.forEachIndexed { index, link ->
        val title = if (ethernet.size == 1) "Ethernet" else "Ethernet · адаптер ${index + 1}"
        add(NetworkDetailGroup(title, listOf(
            "Кабель" to when (link.carrier) { true -> "Подключён"; false -> "Связи по кабелю нет"; null -> Unknown },
            "Скорость Ethernet" to (link.speedMbps?.let { "$it Мбит/с" } ?: Unavailable),
        ) + link.properties.addressFields() + listOf(
            "Получено интерфейсом" to trafficLabel(context, link.receivedBytes),
            "Передано интерфейсом" to trafficLabel(context, link.sentBytes),
        )))
    }
    if (transport != null && defaultProperties.addressFields().isNotEmpty()) {
        add(NetworkDetailGroup("Активная сеть Android", defaultProperties.addressFields()))
    }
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
