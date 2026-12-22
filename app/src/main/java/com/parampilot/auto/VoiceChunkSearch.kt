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

    /** [LEADING_PHRASES] as precompiled matchers (same order). */
    private val LEADING_PHRASE_PATTERNS: List<Regex> =
        LEADING_PHRASES.map { phrase ->
            Regex(
                "^" + phrase.split(" ")
                    .joinToString("\\s+") { Regex.escape(it) } +
                    "[\\s,:;]+(.+)$",
                RegexOption.IGNORE_CASE
            )
        }

    /**
     * Tracker idea #7 (AA voice search): the destination phrase
     * with a leading voice instruction stripped, verbatim
     * otherwise — "Navigate to Tejas school!" -> "Tejas school".
     * The car search runs THIS as its primary query instead of
     * spending a provider call on the whole sentence and only
     * chunking after it fails. Typed text without an instruction
     * prefix comes back unchanged (trimmed), and a bare
     * instruction ("navigate to") also comes back unchanged so
     * the caller never searches an empty string it did not type.
     * Only ONE prefix is stripped: "Find Go To Pizza" keeps its
     * place name. Matching tolerates how transcribers actually
     * punctuate ("Navigate to, Tejas school", double spaces) and
     * matches on the original text, so case-folding can never
     * shift the cut point.
     */
    fun destinationPhrase(text: String): String {
        val trimmed = text.trim()
        for (pattern in LEADING_PHRASE_PATTERNS) {
            val rest = pattern.matchEntire(trimmed)
                ?.groupValues?.get(1)
                ?.trim()?.trimEnd('.', '!', '?')?.trim()
            if (!rest.isNullOrEmpty()) return rest
        }
        return trimmed
    }

    /** Word count with no Regex compile or list allocation —
     *  journal lines on the text-change hot path use this. */
    fun wordCount(text: String): Int {
        var count = 0
        var inWord = false
        for (ch in text) {
            if (ch.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                inWord = true
                count++
            }
        }
        return count
    }

    /**
     * True when [newText] arrived as a whole multi-word phrase
     * rather than being typed into [previousText] — how Android
     * Auto delivers a completed voice search (one text change,
     * no submit, Param 2026-11-21). Typing grows the previous
     * text as a prefix and backspacing shrinks it to a prefix,
     * so a non-prefix jump to 2+ words is voice (or a paste;
     * callers log it as such, never as proof of voice). Used for
     * journal verification that the voice path fired on the car.
     */
    fun arrivedAsFullPhrase(previousText: String, newText: String): Boolean {
        val previous = previousText.trim()
        val new = newText.trim()
        if (new.isEmpty() || new == previous) return false
        if (previous.isNotEmpty() &&
            (new.startsWith(previous, ignoreCase = true) ||
                previous.startsWith(new, ignoreCase = true))
        ) {
            return false
        }
        return wordCount(new) >= 2
    }

    /**
     * Voice-arrival flag transition for one text change: a
     * full-phrase arrival sets it; clearing the box clears it;
     * typing/backspacing within the arrived phrase keeps it
     * (the driver is editing what voice delivered); any other
     * replacement clears it. The car strips a leading voice
     * instruction only while this is set, so a TYPED place name
     * (Whole-phrase delivery only: a host streaming partial
     * transcripts never sets it and keeps the old whole-phrase
     * search + chunk fallback — no regression, just no strip.)
     * starting with instruction words ("Find Wine Bar") is
     * searched verbatim, exactly as before.
     */
    fun nextVoiceArrival(
        wasVoiceArrival: Boolean,
        previousText: String,
        newText: String,
        arrivedAsPhrase: Boolean =
            arrivedAsFullPhrase(previousText, newText)
    ): Boolean {
        if (arrivedAsPhrase) return true
        val previous = previousText.trim()
        val new = newText.trim()
        if (new.isEmpty()) return false
        if (!wasVoiceArrival) return false
        return new.startsWith(previous, ignoreCase = true) ||
            previous.startsWith(new, ignoreCase = true)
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
