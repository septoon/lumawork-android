package ru.lumastack.lumawork.data.tools

import kotlinx.serialization.Serializable

@Serializable data class FirmwareLogEntry(val time: Long, val detail: String)

internal fun List<FirmwareLogEntry>.appendFirmwareLog(time: Long, detail: String, limit: Int = 128): List<FirmwareLogEntry> {
    if (detail.isBlank() || lastOrNull()?.detail == detail) return this
    val entry = FirmwareLogEntry(time, detail)
    // Keep the first entry and the most recent milestones if repeated reconnects fill the log.
    return if (size < limit) this + entry else take(1) + takeLast(limit - 2) + entry
}
