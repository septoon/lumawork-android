package ru.lumastack.lumawork.data.admin

import java.math.BigDecimal
import kotlinx.serialization.Serializable

@Serializable
data class AdminGsmWinterCoefficient(val percent: Double, val months: List<Int>) {
    internal fun validated(): AdminGsmWinterCoefficient {
        if (!percent.isFinite() || parseAdminWinterPercent(adminWinterPercentText(percent)) == null ||
            months.any { it !in 1..12 } || months.distinct().size != months.size) {
            throw AdminFailure.InvalidResponse
        }
        return copy(months = months.sorted())
    }
}

private val adminWinterPercentPattern = Regex("""[0-9]{1,3}(\.[0-9]{1,2})?""")

internal fun parseAdminWinterPercent(text: String): Double? = text.trim().replace(',', '.')
    .takeIf(adminWinterPercentPattern::matches)?.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }

internal fun adminWinterPercentText(value: Double): String =
    BigDecimal.valueOf(value).stripTrailingZeros().toPlainString().replace('.', ',')
