package network.lapis.cloud.client

private val UUID_PATTERN = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

private fun Char.isHexOrDash(): Boolean = this == '-' || this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/**
 * Shortens every UUID (8-4-4-4-12 hex, either case) in [text] to its first eight characters plus an
 * ellipsis, for LIST views only: a journal description like "Mitgliedsbeitrag 3f2a...-...-..." is unreadable
 * with the full id. A UUID that is part of a longer hex or dash run is left alone (no partial matches).
 * Detail views and anything that must stay copyable keep the full text, and the caller shows the full
 * text as the `title`. Pure; never changes stored data.
 */
internal fun abbreviateUuids(text: String): String {
    if (text.length < 36) return text
    val out = StringBuilder()
    var last = 0
    for (match in UUID_PATTERN.findAll(text)) {
        val start = match.range.first
        val end = match.range.last + 1
        val beforeOk = start == 0 || !text[start - 1].isHexOrDash()
        val afterOk = end >= text.length || !text[end].isHexOrDash()
        if (!beforeOk || !afterOk) continue
        out.append(text, last, start).append(text, start, start + 8).append('…')
        last = end
    }
    out.append(text, last, text.length)
    return out.toString()
}
