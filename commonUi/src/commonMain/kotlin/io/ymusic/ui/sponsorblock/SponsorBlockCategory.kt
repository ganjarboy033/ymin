package io.ymusic.ui.sponsorblock

/** The categories sponsor.ajay.app knows; [key] is the wire name and what the setting stores. */
enum class SponsorBlockCategory(val key: String) {
    Sponsor("sponsor"),
    SelfPromo("selfpromo"),
    Interaction("interaction"),
    Intro("intro"),
    Outro("outro"),
    Preview("preview"),
    MusicOffTopic("music_offtopic"),
    Filler("filler"),
    ;

    companion object {
        fun of(key: String): SponsorBlockCategory? = entries.firstOrNull { it.key == key }

        fun parse(raw: String): Set<String> = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        fun encode(keys: Set<String>): String =
            entries.map { it.key }.filter { it in keys }.joinToString(",")
    }
}

/** Drops segments of a known category that is switched off; a category this build does not know passes. */
internal fun List<SponsorBlockSegment>.filterByCategories(enabled: Set<String>): List<SponsorBlockSegment> =
    filter { SponsorBlockCategory.of(it.category) == null || it.category in enabled }
