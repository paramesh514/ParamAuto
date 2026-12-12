package com.parampilot.auto

/**
 * Comma-offline / phone-online navigation (Param, 2026-12-12):
 * when the comma reports no internet but the phone is online, the
 * phone navigates alone — the destination is NOT sent to the
 * comma (it cannot route), no out-of-sync queue chip, and phone
 * guidance + phone-fetched route/ETA carry the trip.
 */
object PhoneOnlyNav {
    fun shouldUsePhoneOnly(commaNetwork: String?, phoneInternet: Boolean): Boolean =
        phoneInternet && commaNetwork?.lowercase() == "offline"
}
