package com.parampilot.auto

/**
 * Settings search index (layer 2, pure; Addendum 175).
 *
 * One entry per settings row: its stable id (the dispatch key for
 * SettingsDialogs.openSettingsEntry), its display title, the group
 * whose subscreen holds it, and user-language aliases. The aliases
 * exist because of the vocabulary problem (Furnas et al. 1987):
 * two people pick the same word for a thing less than 20% of the
 * time, so title-only search fails on words like "wifi" (the row
 * says "Wi-Fi"), "update" (the row says "Comma Software") or
 * "offline maps" (the row says "Maps & offline data").
 *
 * Matching: every word of the query must appear in the entry's
 * title + group + aliases text. Blank query matches nothing (the
 * overview hides the results card).
 */
object SettingsSearchIndex {

    data class Entry(
        val id: String,
        val title: String,
        val group: String,
        val aliases: List<String>
    )

    val entries: List<Entry> = listOf(
        Entry(
            "software_type", "Comma software type", "Comma",
            listOf("no comma", "starpilot", "openpilot", "sunnypilot", "software", "branch", "phone only")
        ),
        Entry(
            "connection_mode", "Connection mode", "Comma",
            listOf("auto", "local", "bluetooth", "cloud", "galaxy", "transport", "connect", "link", "param connect", "param", "watcher", "priority", "rearrange", "drag", "comma connect")
        ),
        Entry(
            "wifi_networks", "Wi-Fi networks", "Comma",
            listOf("wifi", "hotspot", "cellular", "saved networks", "internet", "wireless")
        ),
        Entry(
            "bluetooth_devices", "Bluetooth devices", "Comma",
            listOf("bluetooth", "pair", "devices", "uniden", "radar", "detector", "r8", "r4", "lockouts", "scan")
        ),
        Entry(
            "map_keys", "Map keys & usage", "Maps",
            listOf("mapbox", "google", "api key", "token", "keys", "usage", "key")
        ),
        Entry(
            "providers", "Map providers", "Maps",
            listOf("map provider", "directions", "routing", "sources", "google", "mapbox", "osm", "engine", "priority", "rearrange", "traffic", "vector", "signals", "search", "speed limit", "offline", "cache", "tiles", "api key", "stop signs", "openfreemap")
        ),
        Entry(
            "phone_data", "Phone data", "Maps",
            listOf("phone", "fallback", "location", "speed", "traffic", "toggles", "mobile")
        ),
        Entry(
            "speed_limit", "Speed limit assist", "Maps",
            listOf("speed", "limit", "offset", "slc", "confirmation", "sign")
        ),
        Entry(
            "offline_maps", "Maps & offline data", "Maps",
            listOf("offline", "download", "map pack", "tiles", "no internet")
        ),
        Entry(
            "map_notifications", "Other map apps", "Maps",
            listOf("google maps", "waze", "notification", "notifications", "other maps", "import destination", "auto share", "auto-share", "share destination", "send to comma", "automatic")
        ),
        Entry(
            "voice_guidance", "Voice guidance", "Maps",
            listOf("voice", "speak", "spoken", "announce", "tts", "audio directions", "mute")
        ),
        Entry(
            "usage", "Data & cache usage", "Maps",
            listOf("cache", "tiles", "storage", "counters", "api usage", "space")
        ),
        Entry(
            "simulation", "Route simulation", "Maps",
            listOf("simulate", "demo", "test drive", "turn-by-turn", "fake")
        ),
        Entry(
            "comma_settings", "Comma settings", "Comma",
            // I-42 parity remainder: tmux has no native screen
            // yet (docs/PARITY_REMAINDER.md); searching it lands
            // on the generic Galaxy settings pages instead of
            // finding nothing. StarPort joined the Galaxy page
            // menu 2026-12-17 (tracker idea #13), so its
            // fix-suggestion words land on the same entry.
            // Spotify got its own native sheet 2026-12-21
            // (tracker idea #17, spotify_music_pipe below).
            listOf(
                "lane", "torque", "display", "galaxy settings",
                "device settings", "tuning", "vehicle", "pip",
                "vasm", "blind spot", "starport",
                "experimental fixes", "fix suggestions",
                "head-unit",
                "tmux", "console", "sentry sensitivity",
                "microphone recording", "cabin camera recording",
                "record audio", "recording uploads", "restart needed"
            )
        ),
        Entry(
            "personality", "Driving personality", "Comma",
            listOf("aggressive", "standard", "relaxed", "follow", "profile", "gap")
        ),
        Entry(
            "models_audio", "Driving models & audio", "Comma",
            listOf("model", "sound", "audio", "ai", "laboratory")
        ),
        Entry(
            "spotify_music_pipe", "Spotify & Music Pipe", "Comma",
            listOf(
                "spotify", "music", "pipe", "phone audio", "soloist",
                "car speakers", "audio output", "starport music"
            )
        ),
        Entry(
            "software", "Comma Software", "Comma",
            listOf(
                "update", "version", "reboot", "restart", "upgrade",
                "install", "branch", "rollback", "schedule"
            )
        ),
        Entry(
            "health", "Comma health & caches", "Comma",
            listOf("health", "monitor", "journal", "logs", "transport", "diagnostics")
        ),
        Entry(
            "recordings", "Recordings on comma", "Comma",
            listOf("drives", "videos", "dashcam", "stored", "footage")
        ),
        Entry(
            "cameras", "Comma cameras", "Comma",
            listOf("camera", "snapshot", "photo", "cabin", "road", "picture")
        ),
        Entry(
            "sentry", "Sentry events", "Comma",
            listOf("motion", "parked", "events", "photos", "security")
        ),
        Entry(
            "crash_reports", "Crash reports", "Comma",
            listOf("crash", "logs", "errors", "reports")
        ),
        Entry(
            "drive_history", "Drive history", "Comma",
            listOf("history", "statistics", "totals", "records", "trips")
        ),
        Entry(
            "live_charts", "Live plots & monitor", "Comma",
            listOf(
                "plots", "charts", "graph", "lateral", "longitudinal",
                "acceleration", "cpu", "memory", "monitor", "processes",
                "temperature", "match"
            )
        ),
        Entry(
            "backup", "Settings backup & restore", "Comma",
            listOf("backup", "restore", "reset", "defaults", "export", "import")
        ),
        Entry(
            "recommended_settings", "Recommended comma settings", "Comma",
            listOf(
                "force stop", "stop distance", "slc offsets",
                "model stop time", "recommended"
            )
        ),
        Entry(
            "speed_limit_maps", "Speed Limit Maps", "Maps & navigation",
            listOf("offline", "speed limit", "curve", "maps", "regions", "download")
        ),
        Entry(
            "starpilot_lab", "StarPilot lab", "Comma",
            listOf("starpilot", "experimental", "navigation", "home link", "zerog")
        )
    )

    fun search(query: String): List<Entry> {
        val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        return entries.filter { entry ->
            val haystack = (entry.title + " " + entry.group + " " +
                entry.aliases.joinToString(" ")).lowercase()
            tokens.all { it in haystack }
        }
    }
}
