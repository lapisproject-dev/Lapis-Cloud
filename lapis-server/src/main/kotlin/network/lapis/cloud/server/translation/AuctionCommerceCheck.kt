package network.lapis.cloud.server.translation

/**
 * V1.9.346 (T5) -- the strict number/unit/currency rules for trade-relevant texts (auction title and description). Pure, no I/O.
 * "Better no translation than a wrong one": every deviation means DISCARD (the original is shown).
 *
 * Known limits (documented): number WORDS ("two"), word units ("pieces", "pair"), thousands separators written with a space (fr) and typographic
 * inch signs are either not recognized or lead to a discarded answer.
 */
internal object AuctionCommerceCheck {
    private const val NUMBER = """\d+(?:[.,]\d+)*"""
    private const val UNIT = """mAh|mm|cm|km|kg|kW|MHz|GHz|GB|TB|ml|°C|Hz|m|g|t|l|W|V|A|%|"|'"""

    private val ISO_CODES: Set<String> =
        setOf(
            "LTR",
            "EUR",
            "USD",
            "GBP",
            "GEL",
            "CHF",
            "PLN",
            "RUB",
            "CZK",
            "SEK",
            "NOK",
            "DKK",
            "HUF",
            "RON",
            "BGN",
            "TRY",
            "UAH",
            "JPY",
            "CNY",
        )
    private const val CURRENCY_SYMBOLS = "€$£₾"
    private const val CHECKED_SYMBOLS = "€$£₾%°"

    private val UNIT_AFTER_NUMBER = Regex("""($NUMBER)\s?($UNIT)(?![\p{L}\d])""")
    private val SYMBOL_PREFIX = Regex("""([$CURRENCY_SYMBOLS])\s?($NUMBER)""")
    private val SYMBOL_SUFFIX = Regex("""($NUMBER)\s?([$CURRENCY_SYMBOLS])""")
    private val ISO_SUFFIX = Regex("""($NUMBER)\s?([A-Z]{3})(?![\p{L}\d])""")
    private val ISO_PREFIX = Regex("""(?<![\p{L}\d])([A-Z]{3})\s?($NUMBER)""")
    private val FREE_ISO = Regex("""(?<![\p{L}\d])[A-Z]{3}(?![\p{L}\d])""")
    private val TIMES = Regex("""\d\s?[×x]\s?\d""")

    /**
     * The raw answer (before normalization) has no invisible control character and no non-ASCII digit. Emoji glue (ZWJ, variation selectors) is
     * allowed exactly as often as the source has it, so a correctly returned emoji is not discarded.
     */
    fun rawAnswerAcceptable(
        raw: String,
        source: String = "",
    ): Boolean {
        if (raw.codePoints().anyMatch { isForeignDigit(it) }) return false
        if (raw.codePoints().anyMatch { PartnerTranslationGuard.isInvisibleControl(it) && !isEmojiGlue(it) }) return false
        return glue(raw) == glue(source)
    }

    private fun isEmojiGlue(cp: Int): Boolean = cp == 0x200D || cp in 0xFE00..0xFE0F

    private fun glue(text: String): Map<Int, Int> =
        text
            .codePoints()
            .toArray()
            .filter { isEmojiGlue(it) }
            .groupingBy { it }
            .eachCount()

    /** The source has no non-ASCII digit (a homoglyph digit cannot be checked reliably, so the text is not translated). */
    fun sourceAcceptable(text: String): Boolean = text.codePoints().noneMatch { isForeignDigit(it) }

    private fun isForeignDigit(cp: Int): Boolean =
        cp > 0x7F &&
            (
                Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt() ||
                    cp == 0xB2 ||
                    cp == 0xB3 ||
                    cp == 0xB9 ||
                    cp in 0x2070..0x2079 ||
                    cp in 0x2080..0x2089
            )

    fun sameCommerceFacts(
        source: String,
        answer: String,
    ): Boolean = facts(source) == facts(answer)

    private fun facts(text: String): Map<String, Int> {
        val list = ArrayList<String>()
        UNIT_AFTER_NUMBER.findAll(text).forEach { list += "U|${num(it.groupValues[1])}|${it.groupValues[2]}" }
        SYMBOL_PREFIX.findAll(text).forEach { list += "C|${num(it.groupValues[2])}|${it.groupValues[1]}" }
        SYMBOL_SUFFIX.findAll(text).forEach { list += "C|${num(it.groupValues[1])}|${it.groupValues[2]}" }
        ISO_SUFFIX.findAll(text).filter { it.groupValues[2] in ISO_CODES }.forEach {
            list +=
                "C|${num(it.groupValues[1])}|${it.groupValues[2]}"
        }
        ISO_PREFIX.findAll(text).filter { it.groupValues[1] in ISO_CODES }.forEach {
            list +=
                "C|${num(it.groupValues[2])}|${it.groupValues[1]}"
        }
        FREE_ISO.findAll(text).filter { it.value in ISO_CODES }.forEach { list += "I|${it.value}" }
        TIMES.findAll(text).forEach { list += "X|" + it.value.replace(" ", "").replace('x', '×') }
        text.forEach { if (it in CHECKED_SYMBOLS) list += "S|$it" }
        return list.groupingBy { it }.eachCount()
    }

    private fun num(raw: String): String = raw.replace(',', '.')
}
