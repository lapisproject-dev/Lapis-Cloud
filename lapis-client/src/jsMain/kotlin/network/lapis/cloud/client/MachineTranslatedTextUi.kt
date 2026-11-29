package network.lapis.cloud.client

import io.kvision.i18n.gettext

/*
 * V1.9.347 (T6) -- the pure decisions behind a machine translated text (carpool notes): which text and language the person sees right now and
 * what the switch link says. DOM-free so it is testable without a browser; [machineTranslatedText] (MachineTranslatedText.kt) draws it.
 *
 * The switch between translation and original never calls the server and never stores anything: both texts arrived in the same answer.
 */

/** V1.9.348 (T5b): how the marking line looks. `Default` = carpool notes (unchanged); `Commerce` = offers, which also say the original is binding. */
internal enum class MachineTranslationMarking { Default, Commerce }

internal object MachineTranslatedTextUi {
    /** The eight languages of the translation layer (the same list as the server's `TranslationLanguages.SUPPORTED`). */
    private val SUPPORTED_LANGUAGES = setOf("de", "en", "es", "fr", "it", "nl", "pl", "ru")

    /**
     * What is shown: [text] with the `lang` attribute [lang] (null = no attribute), the label of the switch link and whether the ORIGINAL is
     * shown ([pressed], mapped to `aria-pressed` of the switch: pressed means "the original is on").
     */
    data class View(
        val text: String,
        val lang: String?,
        val linkLabel: String,
        val pressed: Boolean,
    )

    /** Only the eight codes ever reach the `lang` attribute; anything else (also a forged value) is dropped. */
    fun isSupportedLang(code: String?): Boolean = code != null && code in SUPPORTED_LANGUAGES

    private fun langOrNull(code: String?): String? = code?.takeIf { isSupportedLang(it) }

    /** The first view (the translation), or `null` when there is no translation: the caller then draws the plain original without any marking line. */
    fun initial(
        original: String,
        translated: String?,
        sourceLang: String?,
        targetLang: String?,
    ): View? {
        if (translated.isNullOrBlank() || original.isBlank()) return null
        return View(text = translated, lang = langOrNull(targetLang), linkLabel = gettext("Original anzeigen"), pressed = false)
    }

    /** The view after one click on the switch link. */
    fun toggle(
        current: View,
        original: String,
        translated: String,
        sourceLang: String?,
        targetLang: String?,
    ): View =
        if (current.pressed) {
            View(text = translated, lang = langOrNull(targetLang), linkLabel = gettext("Original anzeigen"), pressed = false)
        } else {
            View(text = original, lang = langOrNull(sourceLang), linkLabel = gettext("Übersetzung anzeigen"), pressed = true)
        }

    /** The marking line: always on while a translation is on offer, in both views. */
    fun markingText(marking: MachineTranslationMarking = MachineTranslationMarking.Default): String =
        when (marking) {
            MachineTranslationMarking.Default -> gettext("Maschinell übersetzt")
            MachineTranslationMarking.Commerce -> gettext("Maschinell übersetzt · Original maßgeblich")
        }

    /** The CSS classes of the marking line: the commerce marking is boxed (a second, non-colour channel), no symbol. */
    fun markingClasses(marking: MachineTranslationMarking = MachineTranslationMarking.Default): String =
        when (marking) {
            MachineTranslationMarking.Default -> "text-muted small"
            MachineTranslationMarking.Commerce -> "text-muted small border rounded px-1"
        }

    /**
     * The language wish sent to the server: the primary subtag of the UI language when it is one of the eight codes, otherwise `null` (then the
     * client asks for the plain list and nothing is translated).
     */
    fun requestLanguage(uiLanguage: String?): String? {
        val primary =
            uiLanguage
                ?.trim()
                ?.lowercase()
                ?.substringBefore('-')
                ?.substringBefore('_')
        return primary?.takeIf { isSupportedLang(it) }
    }
}
