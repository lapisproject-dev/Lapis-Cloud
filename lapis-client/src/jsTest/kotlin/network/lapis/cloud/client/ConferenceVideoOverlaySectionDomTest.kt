package network.lapis.cloud.client

import io.kvision.html.span
import kotlinx.browser.document
import network.lapis.cloud.shared.domain.VideoOverlayItemDto
import network.lapis.cloud.shared.domain.VideoOverlayKind
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLSelectElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.KeyboardEventInit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The "Einblendungen" panel (draft F) in a REAL, mounted `Root`: no node at all while the option is off, the radio semantics of every group,
 * the keyboard (arrow keys move AND choose, the corner picker moves by row and column), the hint that describes the switch, the native
 * selects, the disabled segments of an empty corner, "Alles zurücksetzen" / "Rückgängig" with the one polite status node, and that a hostile
 * library name only ever lands as text.
 */
class ConferenceVideoOverlaySectionDomTest {
    private val logoId = "11111111-1111-4111-8111-111111111111"
    private val frameId = "22222222-2222-4222-8222-222222222222"
    private val logo = VideoOverlayItemDto(logoId, VideoOverlayKind.LOGO, "Vereinslogo", 600, 300, "/api/video-overlays/${"A".repeat(43)}")
    private val frame =
        VideoOverlayItemDto(frameId, VideoOverlayKind.FRAME, "Goldrahmen", 1920, 1080, "/api/video-overlays/${"B".repeat(43)}")

    private fun mounted(block: (io.kvision.panel.Root, () -> HTMLElement) -> Unit) = withMountedRoot("video-overlay-section-test", block)

    private fun ui(
        settings: VideoOverlaySettings = VideoOverlaySettings(),
        library: List<VideoOverlayItemDto> = listOf(logo, frame),
        scene: VideoOverlayScene? = null,
        offered: Boolean = true,
        availability: ConferenceBackgroundAvailability = ConferenceBackgroundAvailability.AVAILABLE,
    ) = VideoOverlayUiState(offered, availability, settings, library, libraryLoaded = true, scene = scene, state = VideoOverlayState())

    /** A delay fake: delay 0 runs at once (the render has happened), longer delays wait until [fireLater]. */
    private class FakeDelays {
        val later = mutableListOf<Pair<Int, () -> Unit>>()
        private var nextId = 1

        val schedule: (Int, () -> Unit) -> Int = { delayMs, action ->
            val id = nextId++
            if (delayMs == 0) action() else later += id to action
            id
        }
        val cancel: (Int) -> Unit = { id -> later.removeAll { it.first == id } }

        fun fireLater() {
            val due = later.toList()
            later.clear()
            due.forEach { it.second() }
        }
    }

    private fun io.kvision.core.Container.section(
        offered: Boolean = true,
        availability: ConferenceBackgroundAvailability = ConferenceBackgroundAvailability.AVAILABLE,
        delays: FakeDelays = FakeDelays(),
        onChange: (VideoOverlaySettings) -> Unit = {},
    ) = ConferenceVideoOverlaySection(
        parent = this,
        offered = offered,
        availability = availability,
        onChange = onChange,
        schedule = delays.schedule,
        cancel = delays.cancel,
    )

    private fun HTMLElement.all(selector: String): List<HTMLElement> {
        val list = querySelectorAll(selector)
        return (0 until list.length).map { list.item(it) as HTMLElement }
    }

    /** A radiogroup by its accessible name: `aria-label`, or the text of the element that `aria-labelledby` points at. */
    private fun HTMLElement.group(name: String): HTMLElement =
        assertNotNull(
            all("[role=radiogroup]").firstOrNull { group ->
                group.getAttribute("aria-label") == name ||
                    group.getAttribute("aria-labelledby")?.let { id -> querySelector("#$id")?.textContent?.trim() } == name
            },
            "radiogroup '$name'",
        )

    private fun HTMLElement.radios(): List<HTMLElement> = all("[role=radio]")

    private fun HTMLElement.contentSelect(): HTMLSelectElement =
        assertNotNull(querySelector("select#lapis-conference-video-overlay-content") as? HTMLSelectElement)

    private fun HTMLElement.frameSelect(): HTMLSelectElement =
        assertNotNull(querySelector("select#lapis-conference-video-overlay-frame") as? HTMLSelectElement)

    private fun HTMLSelectElement.choose(value: String) {
        this.value = value
        dispatchEvent(Event("change"))
    }

    private fun HTMLSelectElement.optionTexts(): List<String> =
        (0 until options.length).map {
            options
                .item(it)
                ?.textContent
                .orEmpty()
                .trim()
        }

    private fun HTMLElement.status(): HTMLElement = assertNotNull(querySelector("[role=status]") as? HTMLElement)

    private fun HTMLElement.buttonNamed(text: String): HTMLElement =
        assertNotNull(all("button").firstOrNull { it.textContent.orEmpty().trim() == text }, "button '$text'")

    private fun HTMLElement.noteText(id: String): String? = querySelector("#$id")?.takeIf { !it.hasAttribute("hidden") }?.textContent

    private fun key(
        element: HTMLElement,
        key: String,
    ) = element.dispatchEvent(KeyboardEvent("keydown", KeyboardEventInit(key = key, cancelable = true, bubbles = true)))

    private fun ConferenceVideoOverlaySection.open() = toggleButton!!.getElement()!!.click()

    private val configured =
        VideoOverlaySettings(
            enabled = true,
            corners =
                mapOf(
                    OverlayCorner.TOP_LEFT to CornerSlot(OverlayContent.Library(logoId), OverlaySize.LARGE, OverlayOpacity.STRONG),
                    OverlayCorner.TOP_RIGHT to CornerSlot(OverlayContent.OwnName, OverlaySize.SMALL, OverlayOpacity.FULL),
                ),
            frame = FrameSlot(frameId, OverlayOpacity.STRONG),
        )

    @Test
    fun optionOff_nothingIsInTheDom() {
        mounted { root, element ->
            val section = root.section(offered = false)
            section.render(ui(offered = false))
            root.span("something else")
            assertNull(element().querySelector(".lapis-conference-video-overlay-group"))
            assertNull(element().querySelector("button[aria-controls]"))
            assertFalse(section.present)
            assertEquals(0, element().all("button").size)
        }
    }

    @Test
    fun unsupportedBrowser_theRowStaysDisabledWithAnExplanation_andNoControls() {
        mounted { root, element ->
            val section = root.section(availability = ConferenceBackgroundAvailability.UNSUPPORTED_BROWSER)
            section.render(ui(availability = ConferenceBackgroundAvailability.UNSUPPORTED_BROWSER))
            val toggle = assertNotNull(section.toggleButton?.getElement())
            assertTrue(toggle.hasAttribute("disabled"))
            assertTrue(element().textContent.orEmpty().contains("nicht unterstützt"))
            assertEquals(0, element().all("[role=radio]").size)
        }
    }

    @Test
    fun theToggleRowCarriesTheStateInItsTextAndExposesAriaExpanded() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui())
            val toggle = assertNotNull(section.toggleButton?.getElement())
            assertTrue(toggle.textContent.orEmpty().contains("Einblendungen: Aus"), toggle.textContent)
            assertEquals("false", toggle.getAttribute("aria-expanded"))
            toggle.click()
            assertEquals("true", toggle.getAttribute("aria-expanded"))
            assertNotNull(element().querySelector("#" + toggle.getAttribute("aria-controls")))
            section.render(ui(settings = VideoOverlaySettings(enabled = true)))
            assertTrue(toggle.textContent.orEmpty().contains("Einblendungen: An"), toggle.textContent)
        }
    }

    @Test
    fun theHintDescribesTheSwitch_andFollowsTheSwitchNotWhatIsDrawn() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui())
            section.open()
            val switch = assertNotNull(element().querySelector("button[role=switch]") as? HTMLElement)
            val describedBy = assertNotNull(switch.getAttribute("aria-describedby"))
            val note = assertNotNull(element().querySelector("#$describedBy") as? HTMLElement)
            // Off: the picture stays unchanged -- also with a scene that would be drawn.
            assertTrue(note.textContent.orEmpty().contains("Ihr Bild bleibt unverändert"), note.textContent)
            assertTrue(note.textContent.orEmpty().contains("Ihre Einstellungen bleiben gespeichert"), note.textContent)
            // On, even with nothing drawn (frame-only scene, no scene at all): the honest notice.
            section.render(ui(settings = VideoOverlaySettings(enabled = true), scene = null))
            assertSame(note, element().querySelector("#$describedBy"), "the node stays")
            assertTrue(note.textContent.orEmpty().contains("alle sehen es"), note.textContent)
            assertTrue(note.textContent.orEmpty().contains("Aufnahme und Livestream"), note.textContent)
            assertTrue(note.querySelector(".lapis-conference-overlay-dim")?.hasAttribute("hidden") == true, "dim line is off while on")
        }
    }

    @Test
    fun theSwitch_isARoleSwitch_andAClickAsksForTheFlippedSetting() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val section = root.section(onChange = { changes += it })
            section.render(ui())
            section.open()
            val switch = assertNotNull(element().querySelector("button[role=switch]") as? HTMLElement)
            assertEquals("false", switch.getAttribute("aria-checked"))
            switch.click()
            assertEquals(listOf(VideoOverlaySettings(enabled = true)), changes)
            section.render(ui(settings = VideoOverlaySettings(enabled = true)))
            assertEquals("true", switch.getAttribute("aria-checked"))
            assertTrue(switch.textContent.orEmpty().contains("An"), switch.textContent)
            switch.click()
            assertEquals(false, changes.last().enabled)
        }
    }

    @Test
    fun theCornerPicker_isARadiogroupOfFour_withRovingTabindex_andMovesByRowAndColumn() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui())
            section.open()
            val grid = element().group("Ecke wählen")
            val tiles = grid.radios()
            assertEquals(4, tiles.size)
            assertEquals(listOf("true", "false", "false", "false"), tiles.map { it.getAttribute("aria-checked") })
            assertEquals(listOf("0", "-1", "-1", "-1"), tiles.map { it.getAttribute("tabindex") })
            key(tiles[0], "ArrowRight") // top-left -> top-right
            assertEquals("true", tiles[1].getAttribute("aria-checked"))
            assertEquals("0", tiles[1].getAttribute("tabindex"))
            assertEquals("-1", tiles[0].getAttribute("tabindex"))
            key(tiles[1], "ArrowDown") // top-right -> bottom-right
            assertEquals("true", tiles[3].getAttribute("aria-checked"))
            key(tiles[3], "ArrowLeft") // bottom-right -> bottom-left
            assertEquals("true", tiles[2].getAttribute("aria-checked"))
            key(tiles[2], "ArrowUp") // bottom-left -> top-left
            assertEquals("true", tiles[0].getAttribute("aria-checked"))
            key(tiles[0], "ArrowLeft") // at the edge: nothing moves
            assertEquals("true", tiles[0].getAttribute("aria-checked"))
            assertEquals("Oben links: Leer", tiles[0].getAttribute("aria-label"))
            // Every tile controls the settings group, which exists and is named by its heading.
            val settingsId = assertNotNull(tiles[0].getAttribute("aria-controls"))
            assertTrue(tiles.all { it.getAttribute("aria-controls") == settingsId })
            val settings = assertNotNull(element().querySelector("#$settingsId") as? HTMLElement)
            assertEquals("group", settings.getAttribute("role"))
            val heading = assertNotNull(element().querySelector("#" + settings.getAttribute("aria-labelledby")))
            assertEquals("Einstellungen für Oben links", heading.textContent?.trim())
            key(tiles[0], "ArrowRight")
            assertEquals("Einstellungen für Oben rechts", heading.textContent?.trim(), "the heading is rewritten in place")
        }
    }

    @Test
    fun theTiles_sayWhatTheyHold_inTheirAccessibleNameInTheOrderOfTheText() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui(settings = configured))
            section.open()
            val tiles = element().group("Ecke wählen").radios()
            assertEquals("Oben links: Vereinslogo, Groß · 70 %", tiles[0].getAttribute("aria-label"))
            assertEquals("Oben rechts: Ihr Name, Klein · 100 %", tiles[1].getAttribute("aria-label"))
            assertEquals("Unten links: Leer", tiles[2].getAttribute("aria-label"))
            val text = tiles[0].textContent.orEmpty()
            assertTrue(text.contains("Vereinslogo") && text.contains("Groß") && text.contains("70\u00A0%"), text)
        }
    }

    @Test
    fun contentSizeAndOpacity_chooseForTheSelectedCorner() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val section = root.section(onChange = { changes += it })
            section.render(ui())
            section.open()
            val content = element().contentSelect()
            assertEquals(listOf("Leer", "Ihr Name", "Vereinslogo"), content.optionTexts())
            content.choose("name")
            assertEquals(OverlayContent.OwnName, changes.last().slot(OverlayCorner.TOP_LEFT).content)
            // Another corner: its choices are separate.
            element().group("Ecke wählen").radios()[1].click()
            element().contentSelect().choose(logoId)
            assertEquals(OverlayContent.Library(logoId), changes.last().slot(OverlayCorner.TOP_RIGHT).content)
            section.render(ui(settings = changes.last()))
            val size = element().group("Größe")
            assertEquals(listOf("Klein", "Mittel", "Groß"), size.radios().map { it.textContent?.trim() })
            assertEquals("true", size.radios()[1].getAttribute("aria-checked"), "medium is the default")
            size.radios()[2].click()
            assertEquals(OverlaySize.LARGE, changes.last().slot(OverlayCorner.TOP_RIGHT).size)
            val opacity = element().group("Deckkraft")
            assertEquals(
                listOf("100 %", "70 %", "40 %"),
                opacity.radios().map {
                    it.textContent
                        ?.trim()
                        ?.removePrefix("✓")
                        ?.trim()
                },
            )
            opacity.radios()[2].click()
            assertEquals(OverlayOpacity.LIGHT, changes.last().slot(OverlayCorner.TOP_RIGHT).opacity)
        }
    }

    @Test
    fun aManipulatedSelectValue_changesNothing() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val section = root.section(onChange = { changes += it })
            section.render(ui())
            section.open()
            val select = element().contentSelect()
            val node = document.createElement("option")
            node.setAttribute("value", "not-a-valid-asset-id")
            select.appendChild(node)
            select.choose("not-a-valid-asset-id")
            assertTrue(changes.isEmpty(), "an id that is no canonical asset id is ignored")
        }
    }

    @Test
    fun anArrowKeyInAGroupMovesAndChoosesLikeANativeRadio() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val section = root.section(onChange = { changes += it })
            section.render(
                ui(settings = VideoOverlaySettings(corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot(OverlayContent.OwnName)))),
            )
            section.open()
            val size = element().group("Größe").radios()
            key(size[1], "ArrowRight")
            assertEquals(OverlaySize.LARGE, changes.last().slot(OverlayCorner.TOP_LEFT).size)
            key(size[1], "ArrowLeft")
            assertEquals(OverlaySize.SMALL, changes.last().slot(OverlayCorner.TOP_LEFT).size)
            key(size[1], "End")
            assertEquals(OverlaySize.LARGE, changes.last().slot(OverlayCorner.TOP_LEFT).size)
        }
    }

    @Test
    fun anEmptyCorner_hasDisabledButStillFocusableSegments_withAnExplanation() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val section = root.section(onChange = { changes += it })
            section.render(ui())
            section.open()
            val size = element().group("Größe")
            assertEquals("true", size.getAttribute("aria-disabled"))
            val segments = size.radios()
            assertTrue(segments.all { it.getAttribute("aria-disabled") == "true" && !it.hasAttribute("disabled") })
            val noteId = assertNotNull(segments[0].getAttribute("aria-describedby"))
            assertTrue(element().noteText(noteId).orEmpty().contains("sobald die Ecke einen Inhalt hat"))
            assertTrue(segments.any { it.getAttribute("tabindex") == "0" }, "reachable by keyboard")
            segments[2].click()
            key(segments[1], "ArrowRight")
            assertTrue(changes.isEmpty(), "nothing is chosen for an empty corner")
            // With content they are live again and the note is gone.
            section.render(
                ui(settings = VideoOverlaySettings(corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot(OverlayContent.OwnName)))),
            )
            assertNull(element().group("Größe").getAttribute("aria-disabled"))
            assertNull(element().noteText(noteId))
        }
    }

    @Test
    fun theFrameGroup_offersNoFrameAndTheFrames_andItsOpacityOnlyWithAFrame() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val section = root.section(onChange = { changes += it })
            section.render(ui())
            section.open()
            val frames = element().frameSelect()
            assertEquals(listOf("Kein Rahmen", "Goldrahmen"), frames.optionTexts())
            val extra = assertNotNull(element().querySelector(".lapis-conference-overlay-frame-extra") as? HTMLElement)
            assertTrue(extra.hasAttribute("hidden"), "no frame: no opacity and no 16:9 note")
            frames.choose(frameId)
            assertEquals(frameId, changes.last().frame?.assetId)
            section.render(ui(settings = changes.last()))
            assertEquals(frameId, element().frameSelect().value)
            assertFalse(extra.hasAttribute("hidden"))
            assertTrue(extra.textContent.orEmpty().contains("Querformat (16:9)"))
            val frameOpacity = element().all("[role=radiogroup]").last()
            frameOpacity.radios()[1].click()
            assertEquals(OverlayOpacity.STRONG, changes.last().frame?.opacity)
            element().frameSelect().choose("none")
            assertNull(changes.last().frame)
        }
    }

    @Test
    fun anEmptyLibrary_stillOffersTheName_andSaysThatNothingIsStored_onBothSelects() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui(library = emptyList()))
            section.open()
            assertEquals(listOf("Leer", "Ihr Name"), element().contentSelect().optionTexts())
            assertEquals(listOf("Kein Rahmen"), element().frameSelect().optionTexts())
            val noteId = assertNotNull(element().contentSelect().getAttribute("aria-describedby")).split(" ").first()
            assertTrue(element().noteText(noteId).orEmpty().contains("noch keine Logos oder Rahmen"))
            assertTrue(
                element()
                    .frameSelect()
                    .getAttribute("aria-describedby")
                    .orEmpty()
                    .contains(noteId),
            )
        }
    }

    @Test
    fun anElementThatIsDeletedMeanwhile_isShownAsEmpty_withANotice_andTheStoredValueIsUntouched() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val section = root.section(onChange = { changes += it })
            val settings =
                VideoOverlaySettings(
                    enabled = true,
                    corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot(OverlayContent.Library(logoId))),
                    frame = FrameSlot(frameId),
                )
            section.render(ui(settings = settings, library = listOf(logo, frame)))
            section.open()
            assertEquals("Oben links: Vereinslogo, Mittel · 100 %", element().group("Ecke wählen").radios()[0].getAttribute("aria-label"))
            assertEquals(logoId, element().contentSelect().value)
            section.render(ui(settings = settings, library = emptyList()))
            assertEquals("Oben links: Leer", element().group("Ecke wählen").radios()[0].getAttribute("aria-label"))
            assertEquals("empty", element().contentSelect().value)
            assertEquals("none", element().frameSelect().value)
            val logoNote =
                element()
                    .contentSelect()
                    .getAttribute("aria-describedby")
                    .orEmpty()
                    .split(" ")
            assertTrue(logoNote.any { element().noteText(it).orEmpty().contains("Das gespeicherte Logo ist nicht mehr verfügbar.") })
            val frameNote =
                element()
                    .frameSelect()
                    .getAttribute("aria-describedby")
                    .orEmpty()
                    .split(" ")
            assertTrue(frameNote.any { element().noteText(it).orEmpty().contains("Der gespeicherte Rahmen ist nicht mehr verfügbar.") })
            assertTrue(changes.isEmpty(), "no silent clean-up of the stored settings")
        }
    }

    @Test
    fun theControlsKeepTheirSemantics_afterAnUnrelatedPatchOfTheScreen() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui())
            section.open()
            root.span("an unrelated widget of the call screen")
            root.span("and another one")
            val groups = element().all("[role=radiogroup]")
            assertEquals(4, groups.size, "corners, size, opacity, frame opacity")
            groups.forEach { g ->
                assertTrue(
                    !g.getAttribute("aria-label").isNullOrBlank() || !g.getAttribute("aria-labelledby").isNullOrBlank(),
                )
            }
            assertTrue(element().radios().all { !it.getAttribute("aria-checked").isNullOrBlank() })
            assertEquals(1, element().all("button[role=switch]").size)
            assertEquals(2, element().all("select").size)
        }
    }

    @Test
    fun aFocusedSelect_keepsItsFocus_whenTheLibraryChangesUnderneath() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui(library = listOf(logo)))
            section.open()
            val select = element().contentSelect()
            select.focus()
            assertSame(select, document.activeElement)
            section.render(ui(library = listOf(logo, frame, logo.copy(id = "33333333-3333-4333-8333-333333333333", name = "Neu"))))
            assertSame(select, element().contentSelect(), "the select node is kept")
            assertSame(select, document.activeElement, "and so is its focus")
            assertEquals(listOf("Leer", "Ihr Name", "Vereinslogo", "Neu"), select.optionTexts())
        }
    }

    @Test
    fun aHostileLibraryName_landsOnlyAsText() {
        mounted { root, element ->
            val hostile = "<img src=x onerror=alert(1)>"
            val withControls = "Logo\u0007\u202E<b>x</b>"
            val items =
                listOf(
                    logo.copy(name = hostile),
                    logo.copy(id = "44444444-4444-4444-8444-444444444444", name = withControls),
                )
            val settings =
                VideoOverlaySettings(
                    enabled = true,
                    corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot(OverlayContent.Library(items[0].id))),
                )
            val section = root.section()
            section.render(ui(settings = settings, library = items))
            section.open()
            assertNull(element().querySelector("img"), "no element is created from a name")
            assertNull(element().contentSelect().querySelector("b"), "no element is created from a name")
            assertNull(element().querySelector("[onerror]"))
            val tile = element().group("Ecke wählen").radios()[0]
            assertTrue(tile.getAttribute("aria-label").orEmpty().contains(hostile), "the label carries the raw string as text")
            assertTrue(element().contentSelect().optionTexts().contains(hostile))
            assertTrue(tile.textContent.orEmpty().contains(hostile))
        }
    }

    @Test
    fun aVeryLongLibraryName_isCappedInTilesAndLabels() {
        mounted { root, element ->
            val long = "N".repeat(500)
            val section = root.section()
            section.render(
                ui(
                    settings = VideoOverlaySettings(corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot(OverlayContent.Library(logoId)))),
                    library = listOf(logo.copy(name = long)),
                ),
            )
            section.open()
            val label =
                element()
                    .group("Ecke wählen")
                    .radios()[0]
                    .getAttribute("aria-label")
                    .orEmpty()
            assertTrue(label.length < 150, label.length.toString())
        }
    }

    // ---- reset / undo / status --------------------------------------------------------------------------------------------

    @Test
    fun reset_putsEverythingBack_keepsTheCornerAndTheFocusOnTheButton_andOffersUndo() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val section = root.section(onChange = { changes += it })
            section.render(ui(settings = configured))
            section.open()
            element().group("Ecke wählen").radios()[1].click() // view state: the corner
            val reset = element().buttonNamed("Alles zurücksetzen")
            val undo = element().buttonNamed("Rückgängig")
            assertTrue(undo.hasAttribute("hidden"), "nothing to undo yet")
            reset.focus()
            reset.click()
            assertEquals(listOf(VideoOverlaySettings()), changes)
            assertSame(reset, document.activeElement, "the focus stays on the button")
            assertEquals("true", element().group("Ecke wählen").radios()[1].getAttribute("aria-checked"), "the selected corner stays")
            assertFalse(undo.hasAttribute("hidden"))
            val status = element().status().textContent.orEmpty()
            assertTrue(status.contains("Zurückgesetzt – Einblendungen aus."), status)
            assertTrue(status.contains("Rückgängig stellt sie wieder ein."), status)
        }
    }

    @Test
    fun reset_whenTheSwitchWasOff_saysThatUndoRestoresTheSettings() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui(settings = configured.copy(enabled = false)))
            section.open()
            element().buttonNamed("Alles zurücksetzen").click()
            assertTrue(
                element()
                    .status()
                    .textContent
                    .orEmpty()
                    .contains("Rückgängig stellt Ihre Einstellungen wieder her."),
            )
        }
    }

    @Test
    fun undo_restoresTheWholeSnapshot_focusesReset_andSaysSoForAShortTime() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val delays = FakeDelays()
            val section = root.section(delays = delays, onChange = { changes += it })
            section.render(ui(settings = configured))
            section.open()
            element().buttonNamed("Alles zurücksetzen").click()
            section.render(ui(settings = changes.last()))
            val undo = element().buttonNamed("Rückgängig")
            undo.focus()
            undo.click()
            assertEquals(configured, changes.last(), "switch, corners, sizes, opacities and the frame are back")
            assertSame(element().buttonNamed("Alles zurücksetzen"), document.activeElement)
            assertTrue(undo.hasAttribute("hidden"))
            assertEquals("Wiederhergestellt.", element().status().textContent?.trim())
            delays.fireLater()
            assertEquals(
                "",
                element()
                    .status()
                    .textContent
                    .orEmpty()
                    .trim(),
                "the message goes after its time",
            )
        }
    }

    @Test
    fun undo_survivesAChangeOfTheCorner_butNotARealChange() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val section = root.section(onChange = { changes += it })
            section.render(ui(settings = configured))
            section.open()
            element().buttonNamed("Alles zurücksetzen").click()
            section.render(ui(settings = VideoOverlaySettings()))
            val undo = element().buttonNamed("Rückgängig")
            assertFalse(undo.hasAttribute("hidden"))
            element().group("Ecke wählen").radios()[2].click()
            assertFalse(undo.hasAttribute("hidden"), "a corner is a view, not a setting")
            assertTrue(
                element()
                    .status()
                    .textContent
                    .orEmpty()
                    .contains("Zurückgesetzt"),
                "and its message stays",
            )
            element().contentSelect().choose("name") // a real change
            assertTrue(undo.hasAttribute("hidden"))
            assertEquals(
                "",
                element()
                    .status()
                    .textContent
                    .orEmpty()
                    .trim(),
            )
        }
    }

    @Test
    fun undo_withTheFocusOnIt_handsTheFocusToResetWhenARealChangeRemovesIt() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui(settings = configured))
            section.open()
            element().buttonNamed("Alles zurücksetzen").click()
            section.render(ui(settings = VideoOverlaySettings()))
            val undo = element().buttonNamed("Rückgängig")
            undo.focus()
            element().all("button[role=switch]")[0].click()
            assertSame(element().buttonNamed("Alles zurücksetzen"), document.activeElement)
        }
    }

    @Test
    fun reset_withNothingToReset_saysSoForAShortTime_andChangesNothing() {
        mounted { root, element ->
            val changes = mutableListOf<VideoOverlaySettings>()
            val delays = FakeDelays()
            val section = root.section(delays = delays, onChange = { changes += it })
            section.render(ui())
            section.open()
            element().buttonNamed("Alles zurücksetzen").click()
            assertTrue(changes.isEmpty())
            assertEquals("Es gibt nichts zurückzusetzen.", element().status().textContent?.trim())
            assertTrue(element().buttonNamed("Rückgängig").hasAttribute("hidden"))
            delays.fireLater()
            assertEquals(
                "",
                element()
                    .status()
                    .textContent
                    .orEmpty()
                    .trim(),
            )
        }
    }

    @Test
    fun theStatusRegion_isOneNodeThatIsAlwaysThere_empty_andNeverDisplayNone() {
        mounted { root, element ->
            val section = root.section()
            section.render(ui(settings = configured))
            section.open()
            val status = element().status()
            assertEquals("", status.textContent.orEmpty().trim())
            assertEquals(1, element().all("[role=status]").size)
            assertTrue(!status.hasAttribute("hidden"))
            element().buttonNamed("Alles zurücksetzen").click()
            section.render(ui(settings = VideoOverlaySettings()))
            element().buttonNamed("Rückgängig").click()
            element().buttonNamed("Alles zurücksetzen").click()
            assertSame(status, element().status(), "the same node through every message")
            assertEquals(1, element().all("[role=status]").size)
        }
    }
}
