package com.parampilot.auto

/**
 * I-48: Gemini/voice destination chunked search (pure, layer 2).
 *
 * Voice destinations arrive as free text ("navigate to Tejas
 * school") and a whole-phrase search often finds nothing, even
 * though a single distinctive word would. The rule (Paramesh):
 * split the destination into word chunks, search progressively
 * chunk by chunk, and also match favorites by chunks, then let
 * the user pick from the results — never auto-navigate.
 *
 * No Android types, no network: callers run the queries this
 * returns through their existing search path.
 */
object VoiceChunkSearch {

    /** Leading instruction phrases a voice assistant prepends. */
    private val LEADING_PHRASES = listOf(
        "navigate to", "directions to", "take me to", "drive to",
        "go to", "route to", "find", "search for", "search"
    )

    /** Words that carry no place identity on their own. */
    private val STOP_WORDS = setOf(
        "the", "a", "an", "to", "near", "me", "please", "my"
    )

    /**
     * The destination's word chunks in spoken order: instruction
     * prefix and punctuation stripped, stop words dropped,
     * duplicates removed (case-insensitive, first spelling kept).
     * "Navigate to Tejas school!" -> ["Tejas", "school"].
     */
    fun chunks(text: String): List<String> {
        var rest = text.trim()
        val lower = rest.lowercase()
        for (phrase in LEADING_PHRASES) {
            if (lower == phrase) return emptyList()
            if (lower.startsWith("$phrase ")) {
                rest = rest.substring(phrase.length).trim()
                break
            }
        }
        val seen = HashSet<String>()
        return rest.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }
            .filter { it.lowercase() !in STOP_WORDS }
            .filter { seen.add(it.lowercase()) }
    }

    /**
     * Progressive queries for a voice destination: each chunk on
     * its own in spoken order ("Tejas", then "school"), then each
     * adjacent pair, then the full chunked phrase — deduplicated.
     * A single-chunk destination yields just that chunk.
     */
    fun progressiveQueries(text: String): List<String> {
        val words = chunks(text)
        if (words.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        out.addAll(words)
        for (i in 0 until words.size - 1) {
            out.add("${words[i]} ${words[i + 1]}")
        }
        out.add(words.joinToString(" "))
        return out.toList()
    }

    /**
     * Fallback queries to try after the caller's whole-phrase
     * search came back empty: the progressive queries minus the
     * full phrase (already tried). Empty for single-word input,
     * so typed one-word searches never fan out.
     */
    fun fallbackQueries(text: String): List<String> {
        val words = chunks(text)
        if (words.size < 2) return emptyList()
        val full = words.joinToString(" ")
        return progressiveQueries(text).filter { !it.equals(full, ignoreCase = true) }
    }

    /**
     * Favorites/recents matching any chunk of [text], best first:
     * more matched chunks wins, a whole-phrase name match wins
     * outright, original order breaks ties. Matching is a
     * case-insensitive substring test over name + place text, so
     * "Tejas school" offers a favorite named "Tejas" and one
     * named "Riverside School", ranked by how much they cover.
     */
    fun matchFavorites(
        places: List<NavDestination>,
        text: String
    ): List<NavDestination> {
        val words = chunks(text)
        if (words.isEmpty() || places.isEmpty()) return emptyList()
        val phrase = words.joinToString(" ")
        return places.withIndex()
            .map { (index, place) ->
                val haystack = "${place.name} ${place.placeName}"
                val matched = words.count { haystack.contains(it, ignoreCase = true) }
                val phraseBonus =
                    if (words.size > 1 && place.name.contains(phrase, ignoreCase = true)) {
                        words.size + 1
                    } else {
                        0
                    }
                Triple(index, place, matched + phraseBonus)
            }
            .filter { it.third > 0 }
            .sortedWith(compareByDescending<Triple<Int, NavDestination, Int>> { it.third }
                .thenBy { it.first })
            .map { it.second }
    }
}

/**
 * I-38: POI category chips shared by phone and car search.
 * [label] is the chip/row text; [query] is what actually gets
 * searched (the label alone is too terse for some providers).
 */
object PoiCategories {

    data class Category(val label: String, val query: String)

    val all: List<Category> = listOf(
        Category("Gas", "Gas station"),
        Category("Coffee", "Coffee"),
        Category("EV", "EV charging station"),
        Category("Parking", "Parking")
    )
}
