package com.hex01.radio

/** Shared public endpoints published by 0hex01-radio. No broadcast credentials are needed. */
object StationProtocol {
    const val WEBSITE = "https://0hex01.neocities.org/"
    const val STREAM = "https://radio.primarymail.org/0hex01.mp3"

    fun parseStatus(body: String): StationStatus = when (body.trim()) {
        "LIVE" -> StationStatus.LIVE
        "OFFLINE" -> StationStatus.OFFLINE
        else -> StationStatus.UNKNOWN
    }

    // Three bounded retries. A stopped player must never reconnect on its own.
    fun retryDelay(attempt: Int): Long? = when (attempt) {
        1 -> 2_000L
        2 -> 4_000L
        3 -> 8_000L
        else -> null
    }
}

enum class StationStatus { CHECKING, LIVE, OFFLINE, UNKNOWN }
