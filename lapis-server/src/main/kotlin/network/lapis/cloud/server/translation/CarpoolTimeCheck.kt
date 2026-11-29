package network.lapis.cloud.server.translation

/**
 * V1.9.347 (T6) -- the strict time-of-day and date rule for carpool notes. Pure, no I/O. A model that "helpfully" turns `20.30` into `8.30 pm` or
 * `12.12.` into `12/12` would send a passenger to the wrong place at the wrong time, so every deviation means DISCARD (the original is shown).
 *
 * The check compares the multiset of time and date TOKENS of the ORIGINAL with that of the restored answer: every token must occur as the exact
 * same string, as often as in the source, and the answer may contain none that the source does not have. It must only be called on an answer
 * that already passed the length limits (the regexes are linear, but an oversized answer is not worth scanning).
 */
internal object CarpoolTimeCheck {
    private val TIME = Regex("""\b\d{1,2}[:.]\d{2}\b""")
    private val DATE = Regex("""\b\d{1,2}\.\d{1,2}\.(\d{2,4})?""")

    fun sameTimesAndDates(
        source: String,
        answer: String,
    ): Boolean = tokens(source) == tokens(answer)

    private fun tokens(text: String): Map<String, Int> {
        val list = ArrayList<String>()
        val timeStarts = HashSet<Int>()
        TIME.findAll(text).forEach {
            list += "T|${it.value}"
            timeStarts += it.range.first
        }
        // "um 8.30." (time at the end of a sentence) also looks like a date without a year: the time token already covers it, so it is not
        // counted a second time as a date (otherwise a moved time would discard a correct translation).
        DATE
            .findAll(text)
            .filterNot { it.range.first in timeStarts && it.groupValues[1].isEmpty() }
            .forEach { list += "D|${it.value}" }
        return list.groupingBy { it }.eachCount()
    }
}
