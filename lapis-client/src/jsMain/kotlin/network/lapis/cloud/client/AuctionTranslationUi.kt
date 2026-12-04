package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onClick
import io.kvision.form.check.CheckBox
import io.kvision.form.check.checkBox
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.vPanel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.AuctionDto
import network.lapis.cloud.shared.rpc.IAuctionService

/*
 * V1.9.348 (T5b) -- the client side of the machine translation of auctions: the seller's consent box, the marking of a translated card and the
 * pure decisions behind both. Only title and description are ever translated; the original stays binding (it is what every dialog and every
 * confirmation shows). The consent box mirrors the carpool box ([CarpoolTranslationConsentBox]); the server is the only lock.
 */

/** What a bid, a Sofortkauf or a price proposal refers to when the card showed a translation. */
internal enum class AuctionBasisKind { BID, BUY_NOW, OFFER }

/** The DOM-free decisions. */
internal object AuctionTranslationUiLogic {
    /** Offered when the instance can translate OR the stored consent must stay visible (so it can be withdrawn). */
    fun shown(
        available: Boolean?,
        stored: Boolean,
    ): Boolean = available != null && (available || stored)

    /** V1.9.351: an old consent (text version 1) can be extended to partner servers, only while the instance can translate. */
    fun showPartnerUpgrade(
        stored: Boolean,
        storedVersion: Int,
        available: Boolean?,
    ): Boolean = available == true && stored && storedVersion in 1 until 2

    /** `null` (= no call) when the value did not change. */
    fun valueToSave(
        stored: Boolean,
        checked: Boolean,
    ): Boolean? = if (checked == stored) null else checked

    /** The language wish: the primary subtag of the UI language when it is one of the eight codes, otherwise `null` (the plain list). */
    fun requestLanguage(uiLanguage: String?): String? = MachineTranslatedTextUi.requestLanguage(uiLanguage)

    /** `true` when the card is, or is about to be, shown with a translation next to the original. */
    fun offersTranslation(dto: AuctionDto): Boolean = dto.machineTranslated || dto.translationPending

    /** The sentence in a dialog that names the original as the basis of the commitment. */
    fun bidBasisNotice(kind: AuctionBasisKind): String =
        when (kind) {
            AuctionBasisKind.BID -> gettext("Ihr Gebot bezieht sich auf das Angebot im Original.")
            AuctionBasisKind.BUY_NOW -> gettext("Ihr Kauf bezieht sich auf das Angebot im Original.")
            AuctionBasisKind.OFFER -> gettext("Ihr Preisvorschlag bezieht sich auf das Angebot im Original.")
        }

    /** What the card shows right now: title, description, the `lang` of both, the label of the switch and whether the ORIGINAL is on. */
    data class Texts(
        val title: String,
        val description: String,
        val lang: String?,
        val linkLabel: String,
        val pressed: Boolean,
    )

    private fun langOrNull(code: String?): String? = code?.takeIf { MachineTranslatedTextUi.isSupportedLang(it) }

    private fun translationView(dto: AuctionDto): Texts =
        Texts(
            title = dto.titleTranslated ?: dto.title,
            description = dto.descriptionTranslated ?: dto.description,
            lang = langOrNull(dto.lang),
            linkLabel = gettext("Original anzeigen"),
            pressed = false,
        )

    private fun originalView(dto: AuctionDto): Texts =
        Texts(
            title = dto.title,
            description = dto.description,
            lang = langOrNull(dto.sourceLang),
            linkLabel = gettext("Übersetzung anzeigen"),
            pressed = true,
        )

    /** The first view of a translated card; `null` when there is nothing translated (the plain original is drawn, no switch). */
    fun initialTexts(
        dto: AuctionDto,
        startWithOriginal: Boolean = false,
    ): Texts? {
        if (!dto.machineTranslated || (dto.titleTranslated == null && dto.descriptionTranslated == null)) return null
        return if (startWithOriginal) originalView(dto) else translationView(dto)
    }

    fun toggle(
        current: Texts,
        dto: AuctionDto,
    ): Texts = if (current.pressed) translationView(dto) else originalView(dto)

    /**
     * Takes the translation fields of [fresh] over to the cards that were `translationPending` in [old] and are not [lockedIds] (a card with a
     * focused input or an open dialog is never changed under the hands of the person). Everything else of [old] stays exactly as it was.
     */
    fun mergeTranslations(
        old: List<AuctionDto>,
        fresh: List<AuctionDto>,
        lockedIds: Set<String>,
    ): List<AuctionDto> {
        val byId = fresh.associateBy { it.id }
        return old.map { previous ->
            val update = byId[previous.id]
            if (update == null || !previous.translationPending || previous.id in lockedIds) {
                previous
            } else {
                previous.copy(
                    titleTranslated = update.titleTranslated,
                    descriptionTranslated = update.descriptionTranslated,
                    machineTranslated = update.machineTranslated,
                    lang = update.lang,
                    sourceLang = update.sourceLang,
                    translationPending = update.translationPending,
                )
            }
        }
    }
}

/** Shared by a card and its dialogs: an open confirmation dialog of this card blocks every swap of its texts. */
internal class AuctionCardState {
    var dialogOpen: Boolean = false
}

/** What the screen needs from a drawn card to update its translation in place. */
internal class AuctionCardHandle(
    val auctionId: String,
    private val wasPending: Boolean,
    private val apply: (AuctionDto, Boolean) -> Unit,
    private val locked: () -> Boolean,
) {
    /** The card was drawn with "Übersetzung folgt". */
    fun isPending(): Boolean = wasPending

    /** A focused input of the card or an open dialog: the texts must not change now. */
    fun isLocked(): Boolean = locked()

    /** [startWithOriginal]: a locked card keeps the original on screen and offers the translation as the switch. */
    fun applyTranslation(
        dto: AuctionDto,
        startWithOriginal: Boolean = false,
    ) = apply(dto, startWithOriginal)
}

/** Title, description and the marking line of ONE card; [apply] redraws only these three nodes. */
internal class AuctionCardTexts(
    private val titleDiv: Div,
    private val descriptionDiv: Div,
    host: Container,
    initial: AuctionDto,
) {
    private val line: Div = host.div("") { setStyle("min-height", "1.5rem") }
    private var dto: AuctionDto = initial
    private var current: AuctionTranslationUiLogic.Texts? = null

    init {
        apply(initial, startWithOriginal = false)
    }

    private fun show(texts: AuctionTranslationUiLogic.Texts?) {
        current = texts
        val shownTitle = texts?.title ?: dto.title
        val shownDescription = texts?.description ?: dto.description
        titleDiv.content = sanitizeUntrustedI18nText(shownTitle)
        descriptionDiv.content = sanitizeUntrustedI18nText(shownDescription)
        val lang = texts?.lang
        for (node in listOf(titleDiv, descriptionDiv)) {
            if (lang != null) node.setAttribute("lang", lang) else node.removeAttribute("lang")
        }
    }

    fun apply(
        fresh: AuctionDto,
        startWithOriginal: Boolean,
    ) {
        dto = fresh
        line.removeAll()
        val texts = AuctionTranslationUiLogic.initialTexts(fresh, startWithOriginal)
        show(texts)
        when {
            texts != null -> {
                line.visible = true
                val inner = line.div("") { addCssClasses(MachineTranslatedTextUi.markingClasses(MachineTranslationMarking.Commerce)) }
                inner.span(MachineTranslatedTextUi.markingText(MachineTranslationMarking.Commerce))
                inner.span(" · ")
                val switch: Button = inner.button(texts.linkLabel, style = ButtonStyle.LINK, className = "p-0 align-baseline small")
                switch.setAttribute("type", "button")
                switch.setAttribute("aria-pressed", texts.pressed.toString())
                switch.onClick {
                    val next = AuctionTranslationUiLogic.toggle(current ?: texts, dto)
                    show(next)
                    switch.text = next.linkLabel
                    switch.setAttribute("aria-pressed", next.pressed.toString())
                }
            }
            fresh.translationPending -> {
                line.visible = true
                val inner =
                    line.div("") {
                        addCssClasses("text-muted small")
                        setAttribute("role", "status")
                    }
                inner.span(tr("Übersetzung folgt"))
            }
            else -> line.visible = false
        }
    }
}

/**
 * The availability of the translation for ONE screen load: read once and shared by every card (the answer does not change between two cards).
 * A failure counts as "not available" (the box and the translated list stay invisible).
 */
internal object AuctionTranslationAvailability {
    private var pending: CompletableDeferred<Boolean>? = null

    fun reset() {
        pending = null
    }

    suspend fun get(): Boolean {
        pending?.let { return it.await() }
        val fresh = CompletableDeferred<Boolean>()
        pending = fresh
        fresh.complete(quietly { readAuctionTranslationAvailable() } ?: false)
        return fresh.await()
    }
}

/** Reads the availability through the auction service (members cannot call the admin service). */
internal suspend fun readAuctionTranslationAvailable(): Boolean = rpcService<IAuctionService>().auctionTranslationAvailable()

private var consentBoxSerial = 0

/**
 * The consent box: a checkbox ("Übersetzung erlauben"), the hint (referenced by `aria-describedby`) and, while a given consent is being
 * withdrawn, the notice that the stored translations are deleted. Hidden until the availability is known; stays visible for a stored consent so
 * it can be withdrawn. Used in the create form (below the description) and on the seller's own open auctions.
 */
internal class AuctionTranslationConsentBox(
    parent: Container,
    private val stored: Boolean,
    private val readAvailable: suspend () -> Boolean,
    private val onChange: () -> Unit = {},
    /** V1.9.351: the text version of the stored consent (0 = none or unknown). */
    private val storedTextVersion: Int = 0,
    /** V1.9.351: gives the consent again with the current text; `null` in the create form. */
    private val confirmPartners: (suspend () -> AuctionDto)? = null,
) {
    private val host = parent.vPanel(spacing = 4)
    private val box: CheckBox = host.checkBox(value = stored, label = tr("Übersetzung erlauben"))
    private val help =
        host.div(
            tr(
                "Titel und Beschreibung dürfen beim Aufruf in einer anderen Sprache an den Übersetzungsdienst des Betreibers gesendet werden und werden dann als maschinell übersetzt gekennzeichnet; auch Partnerserver, die auf diese Auktion hinweisen, dürfen den Titel (und nur ihn) an ihren Übersetzungsdienst senden. Preise, Währung, Endzeit, Ihr Name und Zahlungsdaten werden nie gesendet. Verbindlich ist immer das Original.",
            ),
        ) { addCssClasses("text-muted small") }
    private val revoke =
        host.div("") {
            addCssClasses("text-warning small")
            setAttribute("role", "status")
        }
    private val upgrade = host.div("") { addCssClasses("small") }
    private var upgraded = false
    private var available: Boolean? = null

    fun checked(): Boolean = box.value

    /** The value to send with the creation: `true` only while the box is visible and ticked (an invisible box is `false`). */
    fun valueForCreate(): Boolean = visibleNow() && box.value

    /** For a save: `null` = nothing to do. */
    fun valueToSave(): Boolean? = if (!visibleNow()) null else AuctionTranslationUiLogic.valueToSave(stored = stored, checked = box.value)

    fun visibleNow(): Boolean = AuctionTranslationUiLogic.shown(available = available, stored = stored)

    private fun sync() {
        if (visibleNow()) host.show() else host.hide()
        val notice = TranslationConsentUi.revokeNotice(storedConsent = stored, checked = box.value)
        revoke.content = notice ?: ""
        revoke.visible = notice != null
        upgrade.visible =
            !upgraded &&
            confirmPartners != null &&
            AuctionTranslationUiLogic.showPartnerUpgrade(stored = stored, storedVersion = storedTextVersion, available = available)
    }

    private fun buildUpgradeLine(confirm: suspend () -> AuctionDto) {
        upgrade.span(tr("Die Freigabe gilt bisher nur auf diesem Server."))
        upgrade.span(" ")
        val button: Button =
            upgrade.button(
                tr("Auch für Partnerserver freigeben"),
                style = ButtonStyle.LINK,
                className = "p-0 align-baseline small",
            )
        button.setAttribute("type", "button")
        button.onClick {
            button.disabled = true
            AppScope.launch {
                if (guarded { confirm() } != null) {
                    upgraded = true
                    sync()
                } else {
                    button.disabled = false
                }
            }
        }
    }

    fun load() {
        sync()
        AppScope.launch {
            available = quietly { readAvailable() } ?: false
            sync()
        }
    }

    init {
        val id = "lapis-auction-translation-help-${++consentBoxSerial}"
        help.setAttribute("id", id)
        box.input.setAttribute("aria-describedby", id)
        box.subscribe {
            sync()
            onChange()
        }
        confirmPartners?.let { buildUpgradeLine(it) }
        upgrade.visible = false
        host.hide()
    }
}
