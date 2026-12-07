package ru.lumastack.lumawork.data.network

internal enum class CheckResult { Passed, Failed, Unknown }

internal data class NetworkCheck(val title: String, val result: CheckResult, val explanation: String)

internal fun NetworkSnapshot.ethernetDiagnostics(): List<NetworkCheck> = listOf(
    check("Поддержка USB-адаптеров", usbHost,
        "Android сообщает, что устройство может работать с USB-аксессуарами.",
        "Android не сообщает о поддержке USB-аксессуаров. Адаптер может не работать.",
        "Android не предоставил сведения о поддержке USB-аксессуаров."),
    check("USB Ethernet-адаптер", usbAdapters?.isNotEmpty(),
        usbAdapters.orEmpty().joinToString { it.name ?: it.chipset ?: "USB Ethernet-адаптер" },
        "Распознаваемый адаптер не обнаружен. Если он подключён, проверьте OTG, питание и поддержку драйвера.",
        "Android не предоставил список подключённых USB-устройств."),
    check("Подключение Ethernet", true.takeIf { ethernet.isNotEmpty() },
        "Android обнаружил подключение Ethernet.",
        "", "Android пока не подтвердил подключение Ethernet."),
    check("Физическое соединение", carrier,
        "Ethernet-линк установлен.",
        "Ethernet-линк отсутствует. Проверьте кабель и питание второго устройства.",
        "Android не предоставил состояние Ethernet-линка."),
    check("Интернет на Android", when (internet) {
        InternetState.Validated -> true
        InternetState.Disconnected, InternetState.CaptivePortal -> false
        InternetState.Unknown, InternetState.Unvalidated -> null
    }, "Android подтвердил интернет на самом телефоне или планшете.",
        if (internet == InternetState.CaptivePortal) "Сеть требует входа." else "Активное подключение Android отсутствует.",
        "Android пока не подтвердил доступ к интернету."),
    check("Поддержка Ethernet-раздачи", when {
        tethering is TetheringState.Active -> true
        tetheringRestricted -> false
        else -> null
    }, "Система сообщила об активном Ethernet-интерфейсе раздачи.",
        "Политика Android запрещает настройку общего доступа к интернету.",
        "Проверьте, доступен ли переключатель «Ethernet-модем» в настройках с подключённым адаптером и кабелем."),
    check("Активность Ethernet-раздачи", when (tethering) {
        is TetheringState.Active -> true
        TetheringState.Inactive -> false
        TetheringState.Unknown -> null
    }, "Android сообщает о раздаче через Ethernet. Интернет проверяется отдельно на подключённом оборудовании.",
        "Android сообщил об отсутствии активной Ethernet-раздачи.",
        "Система не предоставила достаточно данных, чтобы определить состояние Ethernet-раздачи."),
    check("Подключённое оборудование", null, "", "",
        "Android не предоставляет список Ethernet-клиентов. На подключённом устройстве проверьте, что оно получило IP и шлюз по DHCP, затем проверьте доступ к интернету."),
)

private fun check(title: String, value: Boolean?, passed: String, failed: String, unknown: String) = when (value) {
    true -> NetworkCheck(title, CheckResult.Passed, passed)
    false -> NetworkCheck(title, CheckResult.Failed, failed)
    null -> NetworkCheck(title, CheckResult.Unknown, unknown)
}
