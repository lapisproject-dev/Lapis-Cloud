package network.lapis.cloud.server.clientversion

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

/**
 * V1.9.360: the canvas path (Pixi.js) is scanned like the rest of the package and has its own pins (storage, console, telemetry, names, the one lazy import).
 *
 * Welle V1.9.62 "Begegnungsraum" (B2) -- the privacy and listen-only rules of the encounter client as a source scan (the DOM tests prove the
 * behaviour; this keeps the next change from quietly undoing it). Scope: every file `encounter/Encounter*.kt` of the client. A static scan
 * is a floor, not a proof -- it only sees spellings; the rules it pins:
 *
 * - **Text is text**: no `innerHTML`, no `rich = true` (a chat line, a name, a notice must never become markup). V1.9.196: an entry notice may be a
 *   server-rendered Markdown text; it is inserted by `renderAgreementBody` in `AgreementTextRendering.kt` (outside this package, the ONE rich site of
 *   agreement texts, pinned by `ClientAgreementHtmlTripwireTest`) -- no `Encounter*.kt` file spells `rich = true`, and this scan is unchanged.
 * - **Two storage keys, nothing else**: `localStorage`/`sessionStorage`/`indexedDB` appear only in `EncounterSceneToggle.kt` (every use names
 *   `ENCOUNTER_SCENE_OFF_KEY` -- the "scene off" choice -- or, V1.9.96, `ENCOUNTER_BELL_SOUND_ON_KEY` -- the "bell sound on" choice; no room, no person, no time) and `EncounterDevicePicker.kt` (V1.9.91: every use names
 *   `conferenceDeviceStorageKey(`, the key the video conference already uses; one writer, one remover, device ids only).
 * - **Nothing in the console**: no `console.` at all, so no identity, name, room id or URL can reach a log from this package.
 * - **No exception text**: `.message` of a caught exception is never read (the server's wording is no UI text, see `AppState.guarded`).
 * - **Listen-only**: `getUserMedia`, `mediaDevices`, `enumerateDevices`, `setCamera`, `setMicrophone`, `setScreenShare` (and since V1.9.91 the
 *   device calls `listDevices`, `switchDevice`, `setSinkId`, `devicechange`, `listMicrophones`, `switchMicrophone`) appear only in
 *   `EncounterMediaSession.kt` (the typed lock), `EncounterPulpitControls.kt` (the office holder's own devices), `EncounterAudioOutput.kt`
 *   (the speaker: the only place of `setSinkId`/`enumerateDevices`/`devicechange`) and `EncounterDevicePicker.kt` (the panel).
 * - **No telemetry**: no `sendBeacon`, `analytics`, `gtag`, direct `fetch(`.
 * - **No time trail**: `sentAtEpochMs` appears only in `EncounterMediaSession.kt`, where it is sent as `0L`; no chat/seat rendering shows a time.
 *
 * Gradle runs server tests with `lapis-server` as the working directory.
 */
private val ENCOUNTER_DIR =
    File("../lapis-client/src/jsMain/kotlin/network/lapis/cloud/client/encounter")
        .let { if (it.exists()) it else File("lapis-client/src/jsMain/kotlin/network/lapis/cloud/client/encounter") }

private fun isCommentLine(line: String): Boolean = line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

private fun encounterFiles(): List<File> =
    ENCOUNTER_DIR
        .walkTopDown()
        .filter { it.isFile && it.extension == "kt" && it.name.startsWith("Encounter") }
        .toList()

private fun codeLines(file: File): List<String> = file.readLines().filterNot { isCommentLine(it) }

private val STORAGE = Regex("""\b(?:localStorage|sessionStorage|indexedDB)\b""")
private val CONSOLE = Regex("""\bconsole\s*\.""")
private val EXCEPTION_MESSAGE = Regex("""\.message\b""")
private val INNER_HTML = Regex("""\binnerHTML\b|\brich\s*=\s*true\b""")
private val DEVICE_ACCESS =
    Regex(
        """\b(?:getUserMedia|mediaDevices|enumerateDevices|setCamera|setMicrophone|setScreenShare|""" +
            """listDevices|switchDevice|setSinkId|devicechange|listMicrophones|switchMicrophone)\b""",
    )
private val DEVICE_IDENTIFIERS = Regex("""\b(?:deviceId|rawLabel|ConferenceDeviceOption)\b""")
private val SINK_AND_LIST = Regex("""\b(?:setSinkId|enumerateDevices|devicechange)\b""")
private val FORBIDDEN_OUTPUT_CALLS = Regex("""\b(?:selectAudioOutput|switchActiveDevice)\b|"audiooutput"""")
private val NO_LEAK_CHANNELS =
    Regex(
        """\bconsole\s*\.|\blogger\b|\bpublishData\b|(?<![A-Za-z0-9_.])fetch\(|\bRpc\b|\brpcService\b|\bsend(?:Chat|Reaction|SeatNudge)\b|\baudit\b|\btelemetry\b""",
    )
private val DEVICE_CALLS_IN_SESSION =
    Regex("""\b(?:listDevices|switchDevice|activeDeviceId|listMicrophones|switchMicrophone|activeMicrophoneId)\b""")
private val TELEMETRY = Regex("""\bsendBeacon\b|\banalytics\b|\bgtag\b|\bfetch\b""")
private val SENT_AT = Regex("""\bsentAtEpochMs\b""")

private val LIVEKIT_SESSION =
    File("../lapis-client/src/jsMain/kotlin/network/lapis/cloud/client/livekit/LiveKitRoomSession.kt")
        .let { if (it.exists()) it else File("lapis-client/src/jsMain/kotlin/network/lapis/cloud/client/livekit/LiveKitRoomSession.kt") }

private val SHARED_ENCOUNTER =
    File("../lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/domain/EncounterSpace.kt")
        .let { if (it.exists()) it else File("lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/domain/EncounterSpace.kt") }

private val DEVICE_ALLOWED =
    setOf(
        "EncounterMediaSession.kt",
        "EncounterPulpitControls.kt",
        "EncounterAudioOutput.kt",
        "EncounterDevicePicker.kt",
        // V1.9.363: only listens to the browser's `devicechange` event (no enumeration, no access, no sink) so the proximity audio can re-check
        "EncounterProximitySession.kt",
    )

/** V1.9.363: the one other file that may name `devicechange` (see [DEVICE_ALLOWED]); it must never enumerate devices or set a sink. */
private const val PROXIMITY_SESSION_FILE = "EncounterProximitySession.kt"

private fun findings(
    pattern: Regex,
    allowedFiles: Set<String> = emptySet(),
): List<String> =
    encounterFiles()
        .filter { it.name !in allowedFiles }
        .flatMap { file -> codeLines(file).filter { pattern.containsMatchIn(it) }.map { "${file.name}: ${it.trim()}" } }

/** V1.9.120 -- the files of the conference join/leave tones, the only client files that may create an oscillator. */
private val JOIN_LEAVE_SYNTHESIS_FILES = setOf("ConferenceJoinLeaveSound.kt", "ConferenceJoinLeaveSoundPlayerTest.kt")

class ClientEncounterPrivacyTripwireTest :
    FunSpec({
        test("the scan sees the encounter client (not vacuous): every part of the room is a file of the package") {
            val names = encounterFiles().map { it.name }.toSet()
            names.size shouldBeGreaterThanOrEqual 16
            listOf(
                "EncounterRoom.kt",
                "EncounterMediaSession.kt",
                "EncounterPulpitControls.kt",
                "EncounterSceneToggle.kt",
                "EncounterReactions.kt",
                "EncounterChatPanel.kt",
                "EncounterPresentPanel.kt",
                "EncounterStreamPanel.kt",
                "EncounterBell.kt",
                "EncounterBellSound.kt",
                "EncounterSoundFetch.kt",
            ).forEach { (it in names) shouldBe true }
        }

        test("text is text: no innerHTML and no rich text anywhere in the encounter client") {
            findings(pattern = INNER_HTML).shouldBeEmpty()
        }

        test("browser storage is used in EncounterSceneToggle.kt (scene key) and EncounterDevicePicker.kt (device keys) only") {
            findings(pattern = STORAGE, allowedFiles = setOf("EncounterSceneToggle.kt", "EncounterDevicePicker.kt")).shouldBeEmpty()
            val toggle = encounterFiles().first { it.name == "EncounterSceneToggle.kt" }
            val uses = codeLines(toggle).filter { STORAGE.containsMatchIn(it) && !it.trimStart().startsWith("import ") }
            (uses.size >= 2) shouldBe true
            uses.filterNot { it.contains("ENCOUNTER_SCENE_OFF_KEY") || it.contains("ENCOUNTER_BELL_SOUND_ON_KEY") }.shouldBeEmpty()
        }

        test("V1.9.91: the device picker's storage use is one reader, one writer, one remover -- all on the shared device key, ids only") {
            val picker = encounterFiles().first { it.name == "EncounterDevicePicker.kt" }
            val code = codeLines(picker).filterNot { it.trimStart().startsWith("import ") }
            val uses = code.filter { STORAGE.containsMatchIn(it) }
            withClue("every storage line names the shared key function: $uses") {
                (uses.size == 3) shouldBe true
                uses.filterNot { it.contains("conferenceDeviceStorageKey(") }.shouldBeEmpty()
            }
            code.count { it.contains(".setItem(") } shouldBe 1
            code.count { it.contains(".removeItem(") } shouldBe 1
            // V1.9.96: the picker's bell switch stores nothing itself -- it only calls the model's functions
            code.none { it.contains("ENCOUNTER_BELL_SOUND_ON_KEY") } shouldBe true
            // writer and remover live inside the one function that is called after a person's own choice
            val text = code.joinToString("\n")
            val writer = text.substring(text.indexOf("fun encounterRememberDevice("), text.indexOf("fun encounterRememberDevice(") + 600)
            writer.contains(".setItem(") shouldBe true
            writer.contains(".removeItem(") shouldBe true
            // no key of the encounter room says "encounter ... device" (that would record that this browser visited a room)
            encounterFiles().forEach { f ->
                codeLines(f)
                    .filter { Regex("""\bconst\s+val\s+\w*KEY\w*\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(it) }
                    .filter { it.contains("encounter", ignoreCase = true) && it.contains("device", ignoreCase = true) }
                    .shouldBeEmpty()
            }
            // the scene rule stays word for word true for the room and the tables
            encounterFiles().filter { it.name in setOf("EncounterRoom.kt", "EncounterTables.kt") }.forEach { f ->
                codeLines(f).filterNot { it.trimStart().startsWith("import ") }.filter { STORAGE.containsMatchIn(it) }.shouldBeEmpty()
            }
        }

        test("nothing from the encounter client reaches the console") {
            findings(pattern = CONSOLE).shouldBeEmpty()
        }

        test("the text of a caught exception is never read") {
            findings(pattern = EXCEPTION_MESSAGE).shouldBeEmpty()
        }

        test("camera, microphone and device access exist only in the typed session lock and the office holder's controls") {
            findings(pattern = DEVICE_ACCESS, allowedFiles = DEVICE_ALLOWED).shouldBeEmpty()
            // the lock really is where it is said to be (a vacuous allow-list would hide a move)
            DEVICE_ALLOWED.forEach { name ->
                encounterFiles().first { it.name == name }.let { file ->
                    codeLines(file).any { DEVICE_ACCESS.containsMatchIn(it) }
                } shouldBe
                    true
            }
        }

        test("no telemetry, and the one network request of the encounter client is the sound loader (V1.9.97)") {
            // `fetch` counts in every spelling (`fetch(`, `window.fetch(`, `.fetch(`, `["fetch"]`); the only allowed place is the sound loader
            findings(pattern = TELEMETRY, allowedFiles = setOf("EncounterSoundFetch.kt")).shouldBeEmpty()
            val loaderFile = encounterFiles().first { it.name == "EncounterSoundFetch.kt" }
            val loaderCode = codeLines(loaderFile).filterNot { it.trimStart().startsWith("import ") }
            withClue("exactly one request in the whole package: $loaderCode") {
                loaderCode.filter { TELEMETRY.containsMatchIn(it) }.size shouldBe 1
            }
            // it stands inside the real loader and is made with the fixed, minimal options
            val text = loaderCode.joinToString("\n")
            val loader = text.substring(text.indexOf("val browserEncounterSoundLoader"), text.indexOf("private fun readSoundBody("))
            Regex("""\bfetch\b""").findAll(loader).count() shouldBe 1
            listOf(
                "init.credentials = \"omit\"",
                "init.referrerPolicy = \"no-referrer\"",
                "init.mode = \"same-origin\"",
                "init.redirect = \"error\"",
            ).forEach { option -> withClue("the loader must set $option") { loader.contains(option) shouldBe true } }
            // the url argument is the parameter of the loader, nothing built at the call
            loader.contains(".fetch(url, init)") shouldBe true
            // the callers hand over only the two constants (and never a built string)
            val callers =
                encounterFiles()
                    .filter { it.name != "EncounterSoundFetch.kt" }
                    // the Pixi loader (EncounterCanvasRenderer.kt) is another interface with its own pins, not the sound loader
                    .filter { it.name != "EncounterCanvasRenderer.kt" }
                    .flatMap { f -> codeLines(f).filter { it.contains("loader.load(") }.map { "${f.name}: ${it.trim()}" } }
            callers.size shouldBe 1
            callers.single().contains("loader.load(ctx, slot.url)") shouldBe true
            val bellSound = codeLines(encounterFiles().first { it.name == "EncounterBellSound.kt" }).joinToString("\n")
            bellSound.contains("Slot(ENCOUNTER_CALL_BELL_URL)") shouldBe true
            bellSound.contains("Slot(ENCOUNTER_BLESSING_BELL_URL)") shouldBe true
            Regex("""\bSlot\(""").findAll(bellSound.replace("private class Slot(", "")).count() shouldBe 2
        }

        test("V1.9.97: the sound url literals are the two constants of one directory -- no query, no fragment, no room or person token") {
            val literals =
                encounterFiles().flatMap { f ->
                    codeLines(f).filter { it.contains("encounter-sounds") }.map { "${f.name}: ${it.trim()}" }
                }
            // only the directory constant mentions the path; the two file urls are built from that constant
            literals.size shouldBe 1
            literals.single().contains("ENCOUNTER_SOUNDS_DIR = \"/assets/encounter-sounds-v1\"") shouldBe true
            val fetchCode = codeLines(encounterFiles().first { it.name == "EncounterSoundFetch.kt" })
            val urlLines = fetchCode.filter { it.contains("_URL =") || it.contains("ENCOUNTER_SOUNDS_DIR =") }
            urlLines.size shouldBe 3
            urlLines.forEach { line ->
                line.contains('?') shouldBe false
                line.contains('#') shouldBe false
                Regex("""\$(?!ENCOUNTER_SOUNDS_DIR/)""").containsMatchIn(line) shouldBe false
                Regex("""spaceId|roomId|identity|memberId|sessionId|displayName""", RegexOption.IGNORE_CASE).containsMatchIn(line) shouldBe
                    false
            }
        }

        test("V1.9.97: a recording is loaded only from probe() and prime() -- never from a ring or from play()") {
            val sound = encounterFiles().first { it.name == "EncounterBellSound.kt" }
            val text = codeLines(sound).joinToString("\n")
            Regex("""loader\.load\(""").findAll(text).count() shouldBe 1
            // the loading starts in one function, which only prime() and probe() call
            val callers = Regex("""startLoading\(""").findAll(text).count()
            callers shouldBe 3 // the definition and the two calls

            fun body(name: String): String {
                // the implementation (`override fun` / `private fun`), not the interface declaration
                val start = listOf("override fun $name(", "private fun $name(").map { text.indexOf(it) }.firstOrNull { it >= 0 } ?: -1
                (start >= 0) shouldBe true
                return text.substring(start, text.indexOf("\n    }\n", start))
            }
            body("prime").contains("startLoading(") shouldBe true
            body("probe").contains("startLoading(") shouldBe true
            listOf("play", "start", "onLoaded", "silence", "dispose").forEach { name ->
                withClue("$name must not start a load") { body(name).contains("startLoading(") shouldBe false }
            }
            text.contains("override fun ringCall() = play(") shouldBe true
            text.contains("override fun ringBlessing() = play(") shouldBe true
            // a ring never resets a failure (only probe may)
            Regex("""SlotState\.FAILED\) \w+Slot\.state = SlotState\.IDLE""").findAll(text).count() shouldBe 2
            body("probe").contains("SlotState.IDLE") shouldBe true
        }

        test("V1.9.97: no audio element anywhere in the encounter client, and decoding exists in the sound loader only") {
            val audioElement = Regex("""(?<![A-Za-z0-9_])Audio\(|\bHTMLAudioElement\b""")
            findings(pattern = audioElement).shouldBeEmpty()
            findings(pattern = Regex("""\bdecodeAudioData\b"""), allowedFiles = setOf("EncounterSoundFetch.kt")).shouldBeEmpty()
            codeLines(encounterFiles().first { it.name == "EncounterSoundFetch.kt" }).any { it.contains("decodeAudioData") } shouldBe true
            // detector self-check: `startAudio(` is no audio element
            audioElement.containsMatchIn("    val a = Audio(url)") shouldBe true
            audioElement.containsMatchIn("    startAudio(track)") shouldBe false
            audioElement.containsMatchIn("    val e: HTMLAudioElement") shouldBe true
        }

        test("V1.9.97: the synthesis is gone for good -- no oscillator and none of its constants in the client, main or test") {
            // V1.9.120: the ONLY exemption are the two files of the conference join/leave tones (a short synthesised blip by design, see
            // ConferenceJoinLeaveSound.kt); the encounter room's bell stays a recording, and nothing in the encounter package may synthesise.
            JOIN_LEAVE_SYNTHESIS_FILES shouldBe setOf("ConferenceJoinLeaveSound.kt", "ConferenceJoinLeaveSoundPlayerTest.kt")
            encounterFiles().flatMap { f -> codeLines(f).filter { it.contains("createOscillator") }.toList() }.shouldBeEmpty()
            val synthesis =
                Regex(
                    """\bcreateOscillator\b|\bOscillatorNode\b|\bENCOUNTER_BELL_PARTIAL\w*|\bENCOUNTER_BELL_BASE_HZ\b|""" +
                        """\bENCOUNTER_BELL_STRIKE\w*|\bENCOUNTER_BELL_DECAY_S\b|\bencounterBellTotalSeconds\b""",
                )
            // .../src/jsMain/kotlin/network/lapis/cloud/client/encounter: five levels up is `kotlin` of jsMain, its sibling tree is jsTest
            val jsMainKotlin = generateSequence(ENCOUNTER_DIR.absoluteFile) { it.parentFile }.drop(5).first()
            val roots = listOf(jsMainKotlin, File(jsMainKotlin.parentFile.parentFile, "jsTest/kotlin"))
            val hits =
                roots.flatMap { root ->
                    withClue("${root.path} exists") { root.isDirectory shouldBe true }
                    root
                        .walkTopDown()
                        .filter { it.isFile && it.extension == "kt" && it.name !in JOIN_LEAVE_SYNTHESIS_FILES }
                        .flatMap { f ->
                            codeLines(f).filter { synthesis.containsMatchIn(it) }.map { "${f.name}: ${it.trim()}" }.toList()
                        }.toList()
                }
            hits.shouldBeEmpty()
            synthesis.containsMatchIn("    ctx.createOscillator()") shouldBe true
            synthesis.containsMatchIn("    val unrelated = 1") shouldBe false
        }

        test("the chat time field is sent as zero and never rendered") {
            findings(pattern = SENT_AT, allowedFiles = setOf("EncounterMediaSession.kt")).shouldBeEmpty()
            val sender = encounterFiles().first { it.name == "EncounterMediaSession.kt" }
            codeLines(sender).any { it.contains("sentAtEpochMs = 0L") } shouldBe true
        }

        test("the detectors recognise a positive and a negative example") {
            STORAGE.containsMatchIn("    localStorage.getItem(KEY)") shouldBe true
            STORAGE.containsMatchIn("    val storageKey = x") shouldBe false
            CONSOLE.containsMatchIn("    console.log(identity)") shouldBe true
            CONSOLE.containsMatchIn("    val console2 = x") shouldBe false
            EXCEPTION_MESSAGE.containsMatchIn("    notifyError(e.message)") shouldBe true
            EXCEPTION_MESSAGE.containsMatchIn("    notifyError(tr(\"x\"))") shouldBe false
            INNER_HTML.containsMatchIn("    el.innerHTML = text") shouldBe true
            INNER_HTML.containsMatchIn("    div(text, rich = true)") shouldBe true
            DEVICE_ACCESS.containsMatchIn("    session.setCamera(true)") shouldBe true
            DEVICE_ACCESS.containsMatchIn("    session.sendChat(text)") shouldBe false
            TELEMETRY.containsMatchIn("    window.fetch(url)") shouldBe true
            TELEMETRY.containsMatchIn("    window.asDynamic().fetch(url, init)") shouldBe true
            TELEMETRY.containsMatchIn("    window[\"fetch\"](url)") shouldBe true
            TELEMETRY.containsMatchIn("    fetch(url)") shouldBe true
            TELEMETRY.containsMatchIn("    val prefetchHint = 1") shouldBe false
            TELEMETRY.containsMatchIn("    navigator.sendBeacon(url)") shouldBe true
            SENT_AT.containsMatchIn("    message.sentAtEpochMs") shouldBe true
            DEVICE_ACCESS.containsMatchIn("    session.listDevices(kind)") shouldBe true
            DEVICE_ACCESS.containsMatchIn("    element.setSinkId(id)") shouldBe true
            DEVICE_ACCESS.containsMatchIn("    val listed = devices.size") shouldBe false
            DEVICE_IDENTIFIERS.containsMatchIn("    val id = option.deviceId") shouldBe true
            DEVICE_IDENTIFIERS.containsMatchIn("    val device = 1") shouldBe false
            FORBIDDEN_OUTPUT_CALLS.containsMatchIn("    room.switchActiveDevice(kind, id)") shouldBe true
            FORBIDDEN_OUTPUT_CALLS.containsMatchIn("    devices.selectAudioOutput()") shouldBe true
            FORBIDDEN_OUTPUT_CALLS.containsMatchIn("    if (d.kind == \"audiooutput\")") shouldBe true
            FORBIDDEN_OUTPUT_CALLS.containsMatchIn("    val k = jsKind") shouldBe false
            NO_LEAK_CHANNELS.containsMatchIn("    console.log(label)") shouldBe true
            NO_LEAK_CHANNELS.containsMatchIn("    rpcService<X>().send(id)") shouldBe true
            NO_LEAK_CHANNELS.containsMatchIn("    val label = option.rawLabel") shouldBe false
        }

        // ── Welle V1.9.79: seats ─────────────────────────────────────────────

        test("V1.9.79: the seat nudge is never decoded -- its branch measures the length and reports the SDK identity, nothing else") {
            val text = codeLines(LIVEKIT_SESSION).joinToString("\n")
            val start = text.indexOf("ENCOUNTER_SEAT_NUDGE_TOPIC ->")
            (start >= 0) shouldBe true
            val branch = text.substring(start, text.indexOf("else -> return@onOwned", start))
            listOf("decode", "Json", "TextDecoder", "serializer", "toString", "String(").forEach { forbidden ->
                withClue("the seat nudge branch must not contain '$forbidden': $branch") { branch.contains(forbidden) shouldBe false }
            }
            branch.contains("payload.length > ENCOUNTER_SEAT_NUDGE_MAX_PAYLOAD_BYTES") shouldBe true
            branch.contains("participant.identity") shouldBe true
        }

        test("V1.9.79: the seat nudge payload limit is at most 8 bytes, and the topic is its own") {
            val shared = SHARED_ENCOUNTER.readText()
            val limit = Regex("""ENCOUNTER_SEAT_NUDGE_MAX_PAYLOAD_BYTES\s*=\s*(\d+)""").find(shared)!!.groupValues[1].toInt()
            (limit <= 8) shouldBe true
            shared.contains("\"lapis-encounter-seat\"") shouldBe true
            // the fixed body that is sent fits the limit
            val body = Regex("""ENCOUNTER_SEAT_NUDGE_BODY\s*=\s*"((?:\\.|[^"\\])*)"""").find(LIVEKIT_SESSION.readText())!!.groupValues[1]
            (body.replace("\\\"", "\"").length <= limit) shouldBe true
        }

        test("V1.9.79: no announcement of the room names a person -- the seat sentences carry row and position only") {
            val room = encounterFiles().first { it.name == "EncounterRoom.kt" }
            val announcing = codeLines(room).filter { Regex("""\bannounceSeat\(|\beventLive\.content\s*=""").containsMatchIn(it) }
            (announcing.size >= 5) shouldBe true // the scan is not vacuous: seated, released, taken, busy, newcomer, reactions
            announcing.filter { Regex("""displayName|\bname\b|\.name\b""", RegexOption.IGNORE_CASE).containsMatchIn(it) }.shouldBeEmpty()
            // the vocabulary functions behind them take numbers only
            val vocabulary = encounterFiles().first { it.name == "EncounterVocabulary.kt" }.readText()
            listOf("seatedAnnouncement", "seatReleasedAnnouncement", "seatTakenAnnouncement").forEach { fn ->
                val signature = Regex("""fun $fn\(([^)]*)\)""").find(vocabulary)!!.groupValues[1]
                withClue("$fn($signature)") { signature.contains("String") shouldBe false }
            }
        }

        test("V1.9.79: nothing about seats is stored in the browser, and the seat is never part of a URL") {
            val seatCode =
                encounterFiles().filter { it.name in setOf("EncounterSeating.kt", "EncounterSceneLayout.kt", "EncounterRoom.kt") }
            seatCode.forEach { f ->
                val code = codeLines(f).filterNot { it.trimStart().startsWith("import ") }
                code.filter { STORAGE.containsMatchIn(it) }.shouldBeEmpty()
                code.filter { Regex("""location\.(href|hash|search)|history\.(push|replace)State""").containsMatchIn(it) }.shouldBeEmpty()
            }
        }

        // ── Welle V1.9.80: tables ────────────────────────────────────────────

        test("V1.9.80: the table session type has no camera, no screen and no data method, and a video track is never attached") {
            val media = encounterFiles().first { it.name == "EncounterMediaSession.kt" }
            val text = codeLines(media).joinToString("\n")
            val start = text.indexOf("internal interface EncounterTableSession")
            (start >= 0) shouldBe true
            val body = text.substring(start, text.indexOf("\n}\n", start))
            // exactly three members: connect, microphone, disconnect
            Regex("""suspend fun (\w+)""").findAll(body).map { it.groupValues[1] }.toList() shouldBe
                listOf("connect", "microphone", "disconnect")
            listOf("Camera", "Screen", "sendChat", "sendReaction", "sendSeatNudge", "Data").forEach { forbidden ->
                withClue("EncounterTableSession must not mention '$forbidden'") { body.contains(forbidden) shouldBe false }
            }
            // the audio-only filter of the factory: only a track of kind "audio" is handed on
            val factory =
                text.substring(
                    text.indexOf("private fun tableLiveKitSession"),
                    text.indexOf("internal fun openEncounterTableSession"),
                )
            // V1.9.365: audio as before; video ONLY from the source "camera" (a screen share is dropped unread)
            factory.contains("if (track.kind == \"audio\")") shouldBe true
            factory.contains("track.kind == \"video\" && publication.source == \"camera\"") shouldBe true
            factory.contains("screen") shouldBe false
            // the camera lives in its own one-member interface, never in the three-member session type
            val cam = text.substring(text.indexOf("internal interface EncounterTableCamera"))
            Regex("""suspend fun (\w+)""").findAll(cam.substring(0, cam.indexOf("\n}\n"))).map { it.groupValues[1] }.toList() shouldBe
                listOf("camera")
        }

        test("V1.9.80: nothing about tables is stored in the browser, and a table is never part of a URL") {
            encounterFiles().filter { it.name in setOf("EncounterTables.kt", "EncounterRoom.kt") }.forEach { f ->
                val code = codeLines(f).filterNot { it.trimStart().startsWith("import ") }
                code.filter { STORAGE.containsMatchIn(it) }.shouldBeEmpty()
                code.filter { Regex("""location\.(href|hash|search)|history\.(push|replace)State""").containsMatchIn(it) }.shouldBeEmpty()
            }
        }

        test("V1.9.80: no announcement of a table names a person -- the sentences carry table numbers only") {
            val tables = encounterFiles().first { it.name == "EncounterTables.kt" }
            val announcing = codeLines(tables).filter { Regex("""host\.announce\(""").containsMatchIn(it) }
            (announcing.size >= 6) shouldBe true // the scan is not vacuous
            announcing.filter { Regex("""displayName|\.name\b|initials""", RegexOption.IGNORE_CASE).containsMatchIn(it) }.shouldBeEmpty()
            val room = encounterFiles().first { it.name == "EncounterRoom.kt" }
            codeLines(room)
                .filter { Regex("""announceTable\(""").containsMatchIn(it) && !it.contains("private fun") }
                .filter { Regex("""displayName|\.name\b""", RegexOption.IGNORE_CASE).containsMatchIn(it) }
                .shouldBeEmpty()
        }
        // ── Welle V1.9.91: device selection ─────────────────────────────────────

        test("V1.9.91: setSinkId, enumerateDevices and devicechange exist in EncounterAudioOutput.kt only") {
            findings(pattern = SINK_AND_LIST, allowedFiles = setOf("EncounterAudioOutput.kt", PROXIMITY_SESSION_FILE)).shouldBeEmpty()
            // V1.9.363: the proximity session may listen to `devicechange` and nothing else of this family
            codeLines(encounterFiles().first { it.name == PROXIMITY_SESSION_FILE })
                .filter { Regex("""\b(?:setSinkId|enumerateDevices)\b""").containsMatchIn(it) }
                .shouldBeEmpty()
            val output = encounterFiles().first { it.name == "EncounterAudioOutput.kt" }
            val code = codeLines(output)
            SINK_AND_LIST.let { re ->
                listOf("setSinkId", "enumerateDevices", "devicechange").all { w -> code.any { it.contains(w) } }
            } shouldBe
                true
            // exactly two places set a sink: the `<audio>` elements and (V1.9.96, best effort) the bell's AudioContext
            code.count { it.contains(".setSinkId(") } shouldBe 2
        }

        test("V1.9.91: no output-selection API of the permission kind and no device-kind literal outside the audio output") {
            findings(pattern = FORBIDDEN_OUTPUT_CALLS).shouldBeEmpty()
            encounterFiles().filter { it.name in setOf("EncounterAudioOutput.kt", "EncounterDevicePicker.kt") }.forEach { f ->
                withClue("${f.name} must never ask for a permission") {
                    codeLines(f).filter { Regex("""\bgetUserMedia\b""").containsMatchIn(it) }.shouldBeEmpty()
                }
            }
        }

        test(
            "V1.9.91: a device id or label stays inside the session lock, the audio output and the picker -- and never meets a remote call or a log",
        ) {
            val allowed = setOf("EncounterMediaSession.kt", "EncounterAudioOutput.kt", "EncounterDevicePicker.kt")
            findings(pattern = DEVICE_IDENTIFIERS, allowedFiles = allowed).shouldBeEmpty()
            listOf("EncounterAudioOutput.kt", "EncounterDevicePicker.kt").forEach { name ->
                val file = encounterFiles().first { it.name == name }
                withClue("$name must not touch a log, the network, the audit or the data channel") {
                    codeLines(file).filter { NO_LEAK_CHANNELS.containsMatchIn(it) }.shouldBeEmpty()
                }
            }
            // in the session file the device calls are delegations to the underlying LiveKit session (or declarations), nothing else
            val media = encounterFiles().first { it.name == "EncounterMediaSession.kt" }
            codeLines(media)
                .filter { DEVICE_CALLS_IN_SESSION.containsMatchIn(it) }
                .filterNot { it.contains("fun ") || it.contains("liveKit.") }
                .shouldBeEmpty()
            // the room and the tables hand objects on; they never name a device identifier or a device call
            listOf("EncounterRoom.kt", "EncounterTables.kt").forEach { name ->
                val file = encounterFiles().first { it.name == name }
                withClue("$name must not name a device identifier") {
                    codeLines(
                        file,
                    ).filter { DEVICE_IDENTIFIERS.containsMatchIn(it) || DEVICE_CALLS_IN_SESSION.containsMatchIn(it) }.shouldBeEmpty()
                }
            }
        }

        test("V1.9.91: the table's microphone devices are a narrow interface of their own -- list, switch, read, nothing else") {
            val media = encounterFiles().first { it.name == "EncounterMediaSession.kt" }
            val text = codeLines(media).joinToString("\n")
            val start = text.indexOf("internal interface EncounterTableMicrophoneDevices")
            (start >= 0) shouldBe true
            val body = text.substring(start, text.indexOf("\n}\n", start))
            Regex("""fun (\w+)""").findAll(body).map { it.groupValues[1] }.toList() shouldBe
                listOf("listMicrophones", "switchMicrophone", "activeMicrophoneId")
            listOf("Camera", "Screen", "Data", "Speaker", "audiooutput", "send").forEach { forbidden ->
                withClue("EncounterTableMicrophoneDevices must not mention '$forbidden'") { body.contains(forbidden) shouldBe false }
            }
            // and the V1.9.80 three-member lock is untouched
            val lock = text.substring(text.indexOf("internal interface EncounterTableSession"))
            Regex("""suspend fun (\w+)""").findAll(lock.substring(0, lock.indexOf("\n}\n"))).map { it.groupValues[1] }.toList() shouldBe
                listOf("connect", "microphone", "disconnect")
        }

        test(
            "V1.9.91: the speaker can only come out of the <audio> elements -- webAudioMix is never switched on, and every audio host feeds the output",
        ) {
            codeLines(LIVEKIT_SESSION).filter { it.contains("webAudioMix") }.shouldBeEmpty()
            val host = encounterFiles().first { it.name == "EncounterMediaHost.kt" }
            val text = codeLines(host).joinToString("\n")
            val add = text.substring(text.indexOf("fun add("), text.indexOf("fun remove("))
            add.contains("audioOutput?.apply(") shouldBe true
            val room = encounterFiles().first { it.name == "EncounterRoom.kt" }
            val hosts = codeLines(room).filter { it.contains("EncounterMediaHost(") && !it.contains("class ") }
            hosts.size shouldBe 2
            hosts.all { it.contains("audioOutput") } shouldBe true
        }

        // ── Welle V1.9.95: the blessing ──────────────────────────────────────────

        test("V1.9.95: the blessing packet is accepted before the participant check and is never decoded") {
            val text = codeLines(LIVEKIT_SESSION).joinToString("\n")
            val start = text.indexOf("if (p3 == ENCOUNTER_BLESSING_TOPIC)")
            (start >= 0) shouldBe true
            val participantCheck = text.indexOf("val participant = p1.unsafeCast<RemoteParticipant?>() ?: return@onOwned")
            withClue("the blessing branch must stand BEFORE the line that drops participant-less packets") {
                (start in 0 until participantCheck) shouldBe true
            }
            val branch = text.substring(start, participantCheck)
            listOf("decode", "Json", "TextDecoder", "serializer", "toString", "String(", "identity").forEach { forbidden ->
                withClue("the blessing branch must not contain '$forbidden': $branch") { branch.contains(forbidden) shouldBe false }
            }
            branch.contains("encounterBlessingPacketAccepted(") shouldBe true
            branch.contains("payload.length") shouldBe true
            // the acceptance rule itself: no participant, 1..MAX bytes
            text.contains("!fromParticipant && payloadLength in 1..ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES") shouldBe true
        }

        test("V1.9.95: the blessing topic is its own, the payload limit is at most 16 bytes and the fixed body fits it") {
            val shared = SHARED_ENCOUNTER.readText()
            val limit = Regex("""ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES\s*=\s*(\d+)""").find(shared)!!.groupValues[1].toInt()
            (limit <= 16) shouldBe true
            shared.contains("\"lapis-encounter-blessing\"") shouldBe true
            val payload = Regex("""ENCOUNTER_BLESSING_PAYLOAD\s*=\s*\"\"\"(.*?)\"\"\"""").find(shared)!!.groupValues[1]
            payload shouldBe """{"b":1}"""
            (payload.length <= limit) shouldBe true
            // the topic string exists exactly once in the shared module and nowhere else as a literal
            Regex("\"lapis-encounter-blessing\"").findAll(shared).count() shouldBe 1
        }

        test("V1.9.95: the blessing display keeps no storage, no console, no counter, no name and no time of day") {
            val file = encounterFiles().first { it.name == "EncounterBlessing.kt" }
            val code = codeLines(file).filterNot { it.trimStart().startsWith("import ") }
            code
                .filter {
                    STORAGE.containsMatchIn(
                        it,
                    ) ||
                        CONSOLE.containsMatchIn(it) ||
                        NO_LEAK_CHANNELS.containsMatchIn(it)
                }.shouldBeEmpty()
            code
                .filter {
                    Regex("""\bcount\w*\b|\+\+|displayName|identity|memberId|Date\(|Date\.now|toLocale|\.name\b""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(it)
                }.shouldBeEmpty()
            // the room hands the packet on without any data
            val room = encounterFiles().first { it.name == "EncounterRoom.kt" }
            codeLines(room).any { it.contains("onBlessing = { blessingDisplay.onBlessing() }") } shouldBe true
        }

        test("V1.9.98: the sound-off line is one text literal, a span with a text node, and the blessing adds no storage key") {
            val vocabulary = encounterFiles().first { it.name == "EncounterVocabulary.kt" }
            codeLines(vocabulary).count { it.contains("tr(\"Ton aus\")") } shouldBe 1
            val code =
                codeLines(encounterFiles().first { it.name == "EncounterBlessing.kt" })
                    .filterNot { it.trimStart().startsWith("import ") }
            code.filter { STORAGE.containsMatchIn(it) || INNER_HTML.containsMatchIn(it) }.shouldBeEmpty()
            code.count { it.contains("lapis-encounter-blessing-mute") } shouldBe 1
            code.any { it.contains("terms.soundOffNote()") } shouldBe true
        }

        // ── Welle V1.9.96: the bell ──────────────────────────────────────────────

        test("V1.9.96: the bell packet is accepted before the participant check and is never decoded") {
            val text = codeLines(LIVEKIT_SESSION).joinToString("\n")
            val start = text.indexOf("if (p3 == ENCOUNTER_BELL_TOPIC)")
            (start >= 0) shouldBe true
            val participantCheck = text.indexOf("val participant = p1.unsafeCast<RemoteParticipant?>() ?: return@onOwned")
            withClue("the bell branch must stand BEFORE the line that drops participant-less packets") {
                (start in 0 until participantCheck) shouldBe true
            }
            val branch = text.substring(start, participantCheck)
            listOf("decode", "Json", "TextDecoder", "serializer", "toString", "String(", "identity").forEach { forbidden ->
                withClue("the bell branch must not contain '$forbidden': $branch") { branch.contains(forbidden) shouldBe false }
            }
            branch.contains("encounterBellPacketAccepted(") shouldBe true
            branch.contains("payload.length") shouldBe true
            text.contains("!fromParticipant && payloadLength in 1..ENCOUNTER_BELL_MAX_PAYLOAD_BYTES") shouldBe true
        }

        test("V1.9.96: the bell topic is its own, the payload limit is at most 16 bytes and the fixed body fits it") {
            val shared = SHARED_ENCOUNTER.readText()
            val limit = Regex("""ENCOUNTER_BELL_MAX_PAYLOAD_BYTES\s*=\s*(\d+)""").find(shared)!!.groupValues[1].toInt()
            (limit <= 16) shouldBe true
            shared.contains("\"lapis-encounter-bell\"") shouldBe true
            val payload = Regex("""ENCOUNTER_BELL_PAYLOAD\s*=\s*\"\"\"(.*?)\"\"\"""").find(shared)!!.groupValues[1]
            payload shouldBe """{"v":1}"""
            (payload.length <= limit) shouldBe true
            Regex("\"lapis-encounter-bell\"").findAll(shared).count() shouldBe 1
        }

        test("V1.9.96: only the two known keys exist under lapis.encounter., and neither names a room, a space, a member or an id") {
            val literals =
                encounterFiles()
                    .flatMap { f ->
                        codeLines(f).flatMap {
                            Regex(""""(lapis\.encounter\.[^"]*)"""")
                                .findAll(it)
                                .map { m ->
                                    m.groupValues[1]
                                }.toList()
                        }
                    }.toSet()
            literals shouldBe setOf("lapis.encounter.sceneOff", "lapis.encounter.bellSoundOn")
            literals.forEach { key ->
                key.contains("$") shouldBe false
                Regex(
                    """room|space|member|\bid\b""",
                    RegexOption.IGNORE_CASE,
                ).containsMatchIn(key.removePrefix("lapis.encounter.")) shouldBe
                    false
            }
        }

        test(
            "V1.9.96: the bell sound is stored in one function, removed in the same one, and that function is written only after the person's own change",
        ) {
            val toggle = encounterFiles().first { it.name == "EncounterSceneToggle.kt" }
            val text = codeLines(toggle).joinToString("\n")
            val writer = text.substring(text.indexOf("fun storeEncounterBellSoundOn("))
            writer.contains(".setItem(ENCOUNTER_BELL_SOUND_ON_KEY") shouldBe true
            writer.contains(".removeItem(ENCOUNTER_BELL_SOUND_ON_KEY") shouldBe true
            codeLines(toggle).count { it.contains(".setItem(ENCOUNTER_BELL_SOUND_ON_KEY") } shouldBe 1
            // the writer is named in exactly one other place (the wiring of the switch model) -- never called by a refresh or an open
            val named = encounterFiles().filter { f -> codeLines(f).any { it.contains("storeEncounterBellSoundOn") } }.map { it.name }
            named.toSet() shouldBe setOf("EncounterSceneToggle.kt", "EncounterRoom.kt")
            codeLines(encounterFiles().first { it.name == "EncounterRoom.kt" })
                .filter { it.contains("storeEncounterBellSoundOn") }
                .all { it.contains("write = ::storeEncounterBellSoundOn") } shouldBe true
            // the picker calls the model's writer only inside its `change` handler
            val picker = codeLines(encounterFiles().first { it.name == "EncounterDevicePicker.kt" }).joinToString("\n")
            Regex("""model\.write\(""").findAll(picker).count() shouldBe 1
            val change = picker.substring(picker.indexOf("change = {"))
            (change.indexOf("model.write(") in 0..300) shouldBe true
            // reading in refresh/open never writes: the sync function reads only
            val sync = picker.substring(picker.indexOf("private fun syncBellSwitch()"), picker.indexOf("private inner class Row("))
            sync.contains("write(") shouldBe false
        }

        test("V1.9.96: the bell sign and the bell sound keep no storage, no console, no network, no counter, no name and no time of day") {
            val forbiddenCalls =
                Regex(
                    """(?<![A-Za-z0-9_.])fetch\(|\bAudio\(|"audio"|\bcreateElement\b|\bdecodeAudioData\b|""" +
                        """\bMediaRecorder\b|\bgetUserMedia\b|""" +
                        """\bcreateMediaStreamDestination\b|\bcreateMediaElementSource\b|\bcaptureStream\b|\brpcService\b""" +
                        """|\bconsole\s*\.|\blogger\b""",
                )
            val identity =
                Regex("""\bcount\w*\b|\+\+|displayName|identity|memberId|Date\(|Date\.now|toLocale|\.name\b""", RegexOption.IGNORE_CASE)
            listOf("EncounterBell.kt", "EncounterBellSound.kt").forEach { name ->
                val code = codeLines(encounterFiles().first { it.name == name }).filterNot { it.trimStart().startsWith("import ") }
                withClue("$name must not touch the network, the console, a log, a media capture or an element of its own") {
                    code.filter { forbiddenCalls.containsMatchIn(it) }.shouldBeEmpty()
                }
                code.filter { STORAGE.containsMatchIn(it) || NO_LEAK_CHANNELS.containsMatchIn(it) }.shouldBeEmpty()
                withClue(
                    "$name must not keep a counter, a name or a time of day",
                ) { code.filter { identity.containsMatchIn(it) }.shouldBeEmpty() }
            }
            // V1.9.97: the blessing display may now sound, but never reaches the network, an audio element or a decoder itself
            val blessing =
                codeLines(
                    encounterFiles().first { it.name == "EncounterBlessing.kt" },
                ).filterNot { it.trimStart().startsWith("import ") }
            blessing
                .filter { Regex("""\bfetch\b|(?<![A-Za-z0-9_])Audio\(|\bdecodeAudioData\b""").containsMatchIn(it) }
                .shouldBeEmpty()
            // V1.9.97: the loader file is the one place of the network and the decoder -- but holds no storage, console, log, name, counter or time
            val loader =
                codeLines(
                    encounterFiles().first { it.name == "EncounterSoundFetch.kt" },
                ).filterNot { it.trimStart().startsWith("import ") }
            withClue("EncounterSoundFetch.kt must keep no storage, console, log, identity, counter or time of day") {
                loader
                    .filter {
                        STORAGE.containsMatchIn(
                            it,
                        ) ||
                            NO_LEAK_CHANNELS.containsMatchIn(it) ||
                            identity.containsMatchIn(it)
                    }.shouldBeEmpty()
                loader
                    .filter {
                        Regex(
                            """\bcreateElement\b|\bMediaRecorder\b|\bgetUserMedia\b|\brpcService\b""",
                        ).containsMatchIn(it)
                    }.shouldBeEmpty()
            }
            // the room hands the packet on without any data
            val room = encounterFiles().first { it.name == "EncounterRoom.kt" }
            codeLines(room).any { it.contains("onBell = { bellDisplay?.onBell() }") } shouldBe true
        }

        test("V1.9.96: AudioContext lives in EncounterBellSound.kt only, and the sink of the speaker only in EncounterAudioOutput.kt") {
            findings(
                pattern = Regex("""\bAudioContext\b|\bwebkitAudioContext\b"""),
                allowedFiles = setOf("EncounterBellSound.kt"),
            ).shouldBeEmpty()
            codeLines(encounterFiles().first { it.name == "EncounterBellSound.kt" }).any { it.contains("AudioContext") } shouldBe true
            findings(pattern = SINK_AND_LIST, allowedFiles = setOf("EncounterAudioOutput.kt", PROXIMITY_SESSION_FILE)).shouldBeEmpty()
        }

        // ── Welle V1.9.138: the temporary floor ──────────────────────────────────

        test("V1.9.138: a listener's session type has one media call -- the floor microphone -- and nothing else with a device") {
            val media = encounterFiles().first { it.name == "EncounterMediaSession.kt" }
            val text = codeLines(media).joinToString("\n")
            val start = text.indexOf("internal interface EncounterListenerSession")
            (start >= 0) shouldBe true
            val body = text.substring(start, text.indexOf("\n}\n", start))
            Regex("""suspend fun (\w+)""").findAll(body).map { it.groupValues[1] }.toList() shouldBe
                listOf(
                    "connect",
                    "sendReaction",
                    "sendChat",
                    "sendSeatNudge",
                    "startAudio",
                    "floorMicrophone",
                    "endFloorMicrophone",
                    "disconnect",
                )
            listOf("Camera", "Screen", "listDevices", "switchDevice", "setMicrophone").forEach { forbidden ->
                withClue("EncounterListenerSession must not mention '$forbidden'") { body.contains(forbidden) shouldBe false }
            }
            // the speaker type adds the office holder's own media, and the floor calls of the listener are a no-op there
            val speaker =
                text.substring(
                    text.indexOf("internal interface EncounterSpeakerSession"),
                    text.indexOf("internal class EncounterSessionCallbacks"),
                )
            speaker.contains("floorMicrophone") shouldBe false
        }

        test(
            "V1.9.138: a FloorGrant is made in EncounterFloor.kt only (the server's packet is its one source); its constructor is private",
        ) {
            val media = codeLines(encounterFiles().first { it.name == "EncounterMediaSession.kt" }).joinToString("\n")
            media.contains("class FloorGrant private constructor(") shouldBe true
            val makers = encounterFiles().filter { f -> codeLines(f).any { it.contains("FloorGrant.issue(") } }.map { it.name }
            makers shouldBe listOf("EncounterFloor.kt")
            // no other code builds one by hand, in main or in a test of the production wiring
            encounterFiles().filter { it.name != "EncounterMediaSession.kt" }.forEach { f ->
                codeLines(f).filter { Regex("""\bFloorGrant\(""").containsMatchIn(it) }.shouldBeEmpty()
            }
        }

        test("V1.9.138: the floor files keep no storage, no console, no wall clock, no canvas, no network and name nobody") {
            val floorFiles = encounterFiles().filter { it.name == "EncounterFloor.kt" || it.name == "EncounterFloorBanner.kt" }
            floorFiles.map { it.name }.toSet() shouldBe setOf("EncounterFloor.kt", "EncounterFloorBanner.kt")
            floorFiles.forEach { f ->
                val code = codeLines(f).filterNot { it.trimStart().startsWith("import ") }
                withClue("${f.name} must not touch storage, console, network or the data channel") {
                    code
                        .filter {
                            STORAGE.containsMatchIn(
                                it,
                            ) ||
                                CONSOLE.containsMatchIn(it) ||
                                NO_LEAK_CHANNELS.containsMatchIn(it)
                        }.shouldBeEmpty()
                }
                withClue("${f.name} must not use the wall clock or a canvas") {
                    code
                        .filter {
                            Regex(
                                """Date\.now|\bDate\(|\bcanvas\b|\bCanvas\b|toLocale|System\.currentTimeMillis""",
                            ).containsMatchIn(it)
                        }.shouldBeEmpty()
                }
                withClue("${f.name} must name nobody") {
                    code
                        .filter { Regex("""displayName|identity|memberId|\.name\b""", RegexOption.IGNORE_CASE).containsMatchIn(it) }
                        .shouldBeEmpty()
                }
                code.filter { DEVICE_ACCESS.containsMatchIn(it) || DEVICE_IDENTIFIERS.containsMatchIn(it) }.shouldBeEmpty()
            }
        }

        test("V1.9.138: the room reaches the microphone only through floorMicrophone/endFloorMicrophone, and announces no name") {
            val room = codeLines(encounterFiles().first { it.name == "EncounterRoom.kt" })
            room.count { it.contains("session?.floorMicrophone(") } shouldBe 1
            room
                .filter {
                    it.contains("setFloorMicrophone") || it.contains("openFloorMicrophone") || it.contains("closeFloorMicrophone")
                }.shouldBeEmpty()
            // every announcement of the floor goes through the one fixed-sentence function; floorLive gets nothing else
            room.filter { it.contains("floorLive.content") }.size shouldBe 2
            room.filter { it.contains("floorLive.content = sentence") }.size shouldBe 1
        }

        test(
            "V1.9.138: the floor packet is accepted before the participant check, never from a participant, and is parsed by the shared strict parser",
        ) {
            val text = codeLines(LIVEKIT_SESSION).joinToString("\n")
            val start = text.indexOf("if (p3 == ENCOUNTER_FLOOR_TOPIC)")
            (start >= 0) shouldBe true
            val participantCheck = text.indexOf("val participant = p1.unsafeCast<RemoteParticipant?>() ?: return@onOwned")
            withClue("the floor branch must stand BEFORE the line that drops participant-less packets") {
                (start in 0 until participantCheck) shouldBe true
            }
            val branch = text.substring(start, participantCheck)
            branch.contains("if (fromParticipant || payload.length !in 1..ENCOUNTER_FLOOR_MAX_PAYLOAD_BYTES) return@onOwned") shouldBe true
            branch.contains("encounterFloorPacket(fromParticipant = false, payload = bytes)") shouldBe true
            listOf("Json", "TextDecoder", "identity").forEach { forbidden -> branch.contains(forbidden) shouldBe false }
            // the narrow microphone path: the flag, the three functions, and the general microphone call stays behind publishEnabled
            text.contains("private var floorMicrophoneOpen = false") shouldBe true
            val setFloor = text.substring(text.indexOf("internal suspend fun setFloorMicrophone("))
            (setFloor.indexOf("if (!floorMicrophoneOpen) return publishLockedFailure()") in 0..400) shouldBe true
            val general = text.substring(text.indexOf("suspend fun setMicrophone("), text.indexOf("suspend fun setMicrophone(") + 300)
            general.contains("if (!publishEnabled) return publishLockedFailure()") shouldBe true
        }

        test("V1.9.138: the floor topic and its limit are the shared constants; the topic literal exists once, the limit is at most 64") {
            val shared = SHARED_ENCOUNTER.readText()
            Regex("\"lapis-encounter-floor\"").findAll(shared).count() shouldBe 1
            val limit = Regex("""ENCOUNTER_FLOOR_MAX_PAYLOAD_BYTES\s*=\s*(\d+)""").find(shared)!!.groupValues[1].toInt()
            (limit <= 64) shouldBe true
            Regex("\"lapis-encounter-floor\"").findAll(LIVEKIT_SESSION.readText()).count() shouldBe 0
        }

        test(
            "V1.9.152: the room templates are decoration -- the two layout files know no member, identity, seat occupancy, roster, storage or channel",
        ) {
            val layoutFiles = encounterFiles().filter { it.name in setOf("EncounterRoomLayouts.kt", "EncounterRoomLayoutChoice.kt") }
            withClue("the scan sees both files") { layoutFiles.size shouldBe 2 }
            val person =
                Regex(
                    """\b(?:Member\w*|memberId|identity|displayName|initials|EncounterPresentDto|SeatSlot|SeatGridModel|SeatCell|""" +
                        """presentPeople|roster|participants?|isGuest|myRole|EncounterTerms|EncounterSpaceDto)\b""",
                )
            layoutFiles.forEach { file ->
                val code = codeLines(file).filterNot { it.trimStart().startsWith("import ") }
                withClue("${file.name} names a person or a seat: ${code.filter { person.containsMatchIn(it) }}") {
                    code.filter { person.containsMatchIn(it) }.shouldBeEmpty()
                }
                code
                    .filter {
                        STORAGE.containsMatchIn(
                            it,
                        ) ||
                            CONSOLE.containsMatchIn(it) ||
                            NO_LEAK_CHANNELS.containsMatchIn(it)
                    }.shouldBeEmpty()
                code.filter { EXCEPTION_MESSAGE.containsMatchIn(it) || INNER_HTML.containsMatchIn(it) }.shouldBeEmpty()
            }
            // the shared template type carries no person either: an enum of four names and two pure functions
            val shared = SHARED_ENCOUNTER.readText()
            val enumBody = Regex("""enum class EncounterRoomLayout \{([^}]*)}""").find(shared)!!.groupValues[1]
            enumBody
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet() shouldBe setOf("NAVE", "FOYER", "HALL", "SMALL_GROUP")
        }

        // ── Welle V1.9.166: the grid map in the browser ───────────────────

        val mapFiles = {
            encounterFiles().filter {
                it.name == "EncounterMap.kt" ||
                    it.name == "EncounterMapView.kt" ||
                    it.name == "EncounterMapOverlay.kt" ||
                    // V1.9.359: "Gehe zu ..." and the overview in the bar are map files too: the same bans apply to them
                    it.name == "EncounterMapJumpMenu.kt" ||
                    it.name == "EncounterMiniMap.kt"
            }
        }

        test("V1.9.166: the map files exist, and they use no canvas, no storage, no console, no title and no innerHTML") {
            mapFiles().map { it.name }.toSet() shouldBe
                setOf("EncounterMap.kt", "EncounterMapView.kt", "EncounterMapOverlay.kt", "EncounterMapJumpMenu.kt", "EncounterMiniMap.kt")
            val forbidden =
                Regex(
                    """\bcanvas\b|\bgetContext\b|\blocalStorage\b|\bsessionStorage\b|\bindexedDB\b|\bcookie\b|\bconsole\s*\.|\.message\b|\binnerHTML\b|\btitle\s*=|\bsendBeacon\b|\bfetch\b""",
                )
            mapFiles().forEach { file ->
                val code = codeLines(file).filterNot { it.trimStart().startsWith("import ") }
                withClue(
                    "${file.name}: ${code.filter { forbidden.containsMatchIn(it) }}",
                ) { code.filter { forbidden.containsMatchIn(it) }.shouldBeEmpty() }
            }
        }

        test("V1.9.166: the only data attribute of the map is the tile index; no name reaches an aria-label, a title or an attribute") {
            val dataAttributes = Regex("""["']data-[a-z-]+["']""")
            mapFiles().forEach { file ->
                val used =
                    codeLines(file)
                        .flatMap { line ->
                            dataAttributes.findAll(line).map { it.value.trim('"', '\'') }.toList()
                        }.toSet()
                withClue("${file.name} data attributes: $used") { (used - "data-cell").shouldBeEmpty() }
            }
            // V1.9.167: the layer's own close button is checked like the view's controls
            val view =
                codeLines(mapFiles().first { it.name == "EncounterMapView.kt" }) +
                    codeLines(mapFiles().first { it.name == "EncounterMapOverlay.kt" })
            // every setAttribute that takes a value names no person: its value is a fixed literal, a gettext sentence, an id constant or the tile index
            view
                .filter {
                    it.contains("setAttribute(") &&
                        Regex("""setAttribute\("(?:aria-label|title|aria-description|alt)",""").containsMatchIn(it)
                }.forEach { line ->
                    withClue(line) { Regex("""gettext\(|\blabel\b|"true"|"[A-Za-z -]+"\)""").containsMatchIn(line) shouldBe true }
                    line.contains("name") shouldBe false
                    line.contains("initials") shouldBe false
                }
        }

        test("V1.9.166: names appear only through the sanitising helper (the vicinity list), the figures through untrustedContent") {
            val view = codeLines(mapFiles().first { it.name == "EncounterMapView.kt" })
            view.count { it.contains("untrustedContent(") } shouldBe 3
            view.none { Regex("""\.content\s*=\s*(?:person|name|model\.near)""").containsMatchIn(it) } shouldBe true
        }

        test("V1.9.166: the map code names no pulpit word and does not branch on the profile (only the vocabulary does)") {
            mapFiles().forEach { file ->
                val code = codeLines(file)
                code.none { Regex("""\bEncounterProfile\b|\.profile\b""").containsMatchIn(it) } shouldBe true
            }
        }

        test("V1.9.360: the ONE profile exception: EncounterMapRenderer.kt compares the profile (canvas for ASSEMBLY), exactly twice") {
            val renderer = codeLines(encounterFiles().first { it.name == "EncounterMapRenderer.kt" }).map { it.trim() }
            renderer.filter { it.contains("EncounterProfile.ASSEMBLY") } shouldBe
                listOf(
                    "inputs.profile == EncounterProfile.ASSEMBLY &&",
                    "): Boolean = profile == EncounterProfile.ASSEMBLY && mapEnabled",
                )
        }

        test("V1.9.166: the map packet branch of the live session accepts only a server packet and the topic is its own") {
            val code = LIVEKIT_SESSION.readText()
            val branch =
                code.substring(
                    code.indexOf("if (p3 == ENCOUNTER_MAP_TOPIC)"),
                    code.indexOf("if (p3 == ENCOUNTER_RECORDING_TOPIC)"),
                )
            branch shouldContain "fromParticipant || payload.length !in 1..ENCOUNTER_MAP_MAX_PAYLOAD_BYTES"
            branch shouldContain "encounterMapPacket(fromParticipant = false"
            // the branch sits BEFORE the participant check
            (
                code.indexOf("if (p3 == ENCOUNTER_MAP_TOPIC)") <
                    code.indexOf("val participant = p1.unsafeCast<RemoteParticipant?>() ?: return@onOwned")
            ) shouldBe
                true
        }

        test(
            "V1.9.166: a guest never gets a map controller and the map is built only after the presence list says the viewer is no guest",
        ) {
            val room = codeLines(encounterFiles().first { it.name == "EncounterRoom.kt" })
            val text = room.joinToString("\n")
            val ensure = text.substring(text.indexOf("private fun ensureMap()"), text.indexOf("private fun ensureMap()") + 900)
            ensure shouldContain "if (me.isGuest) return"
            ensure shouldContain "!space.mapEnabled"
        }

        // ── Welle V1.9.167: the map layer and the dock button ─────────────

        val roomText = { codeLines(encounterFiles().first { it.name == "EncounterRoom.kt" }).joinToString("\n") }
        val bodyOf = { text: String, header: String ->
            val start = text.indexOf(header)
            check(start >= 0) { "no $header" }
            text.substring(start, text.indexOf("\n    }\n", start))
        }

        test(
            "V1.9.167: the map button and its twin exist only inside buildMapButton, which is called once, from ensureMap, after the guest guard",
        ) {
            val text = roomText()
            val build = bodyOf(text, "private fun buildMapButton()")
            val ensure = bodyOf(text, "private fun ensureMap()")
            listOf("ActionIcon.MAP_OPEN", "EncounterControlSlot.Map").forEach { token ->
                val everywhere = Regex(Regex.escape(token)).findAll(text).count()
                withClue(token) { everywhere shouldBe Regex(Regex.escape(token)).findAll(build).count() }
                (build.contains(token)) shouldBe true
            }
            Regex("""\bbuildMapButton\(\)""").findAll(text).count() shouldBe 2 // the declaration and one call
            val guard = ensure.indexOf("if (me.isGuest) return")
            val call = ensure.indexOf("buildMapButton()")
            (guard in 0 until call) shouldBe true
            (guard < ensure.indexOf("EncounterMapOverlay(")) shouldBe true
        }

        test("V1.9.167: the map layer is built only inside ensureMap and the room's slot order lists the map only for a room with a map") {
            val text = roomText()
            val ensure = bodyOf(text, "private fun ensureMap()")
            Regex("""EncounterMapOverlay\(""").findAll(text).count() shouldBe 1
            ensure shouldContain "EncounterMapOverlay("
            text shouldContain "map = space.mapEnabled"
        }

        test("V1.9.167: the map layer stores nothing in the browser, opens no channel and writes no name") {
            val file = encounterFiles().first { it.name == "EncounterMapOverlay.kt" }
            val code = codeLines(file).filterNot { it.trimStart().startsWith("import ") }
            code
                .filter {
                    STORAGE.containsMatchIn(
                        it,
                    ) ||
                        CONSOLE.containsMatchIn(it) ||
                        NO_LEAK_CHANNELS.containsMatchIn(it)
                }.shouldBeEmpty()
            code.filter { EXCEPTION_MESSAGE.containsMatchIn(it) || INNER_HTML.containsMatchIn(it) }.shouldBeEmpty()
            code
                .filter {
                    Regex(
                        """\b(?:memberId|identity|displayName|initials|EncounterPresentDto|isGuest)\b""",
                    ).containsMatchIn(it)
                }.shouldBeEmpty()
            // the notice of the room stays untrusted text
            code.count { it.contains("untrustedDiv(") } shouldBe 1
        }

        // ── Welle V1.9.359: "Gehe zu ...", the overview in the bar ─────────

        test(
            "V1.9.359: the overview is built once, from ensureMap, after the guest guard; its slot is named in the bar file and buildMiniMap only",
        ) {
            val text = roomText()
            val build = bodyOf(text, "private fun buildMiniMap()")
            val ensure = bodyOf(text, "private fun ensureMap()")
            Regex("""\bbuildMiniMap\(\)""").findAll(text).count() shouldBe 2 // the declaration and one call
            val guard = ensure.indexOf("if (me.isGuest) return")
            val call = ensure.indexOf("buildMiniMap()")
            (guard in 0 until call) shouldBe true
            (call < ensure.indexOf("controller.start()")) shouldBe true
            Regex("""EncounterControlSlot\.MiniMap""").findAll(text).count() shouldBe
                Regex("""EncounterControlSlot\.MiniMap""").findAll(build).count()
            build.contains("EncounterControlSlot.MiniMap") shouldBe true
            Regex("""\bEncounterMiniMap\(""").findAll(text).count() shouldBe 1
            // it is built exactly where the guard stands: never in the dock builders
            text shouldContain "miniMap = space.mapEnabled"
        }

        test(
            "V1.9.359: whether the overview is wanted is a plain field of the tab -- it never meets a storage, a cookie, the address or the history",
        ) {
            val text = roomText()
            val lines = text.lines().filter { it.contains("miniMapWanted") }
            lines.isEmpty() shouldBe false
            lines
                .filter {
                    Regex(
                        """STORAGE|localStorage|sessionStorage|cookie|\blocation\b|\bhistory\b""",
                    ).containsMatchIn(it)
                }.shouldBeEmpty()
            text.contains("private var miniMapWanted = false") shouldBe true
            // and the same for the other files that know the switch
            mapFiles().forEach { file ->
                codeLines(file).filter { it.contains("miniMap", ignoreCase = true) && STORAGE.containsMatchIn(it) }.shouldBeEmpty()
            }
        }

        test(
            "V1.9.359: the overview and the jump list set no title, no data attribute but the tile index, and no label that names a person",
        ) {
            listOf("EncounterMiniMap.kt", "EncounterMapJumpMenu.kt").forEach { name ->
                val code = codeLines(mapFiles().first { it.name == name })
                withClue(name) {
                    code.filter { Regex("""\btitle\b""").containsMatchIn(it) }.shouldBeEmpty()
                    code.filter { Regex("""["']data-[a-z-]+["']""").containsMatchIn(it) }.shouldBeEmpty()
                    code.filter { it.contains("setAttribute(\"aria-label\"") }.forEach { line ->
                        Regex("""gettext\(|\blabel\b|"[A-Za-z -]+"\)""").containsMatchIn(line) shouldBe true
                        line.contains("name") shouldBe false
                        line.contains("initials") shouldBe false
                    }
                    // no name and no initial reaches the page: no untrusted text, no person
                    code.filter { it.contains("untrustedContent(") || it.contains("untrustedDiv(") }.shouldBeEmpty()
                    code
                        .filter {
                            Regex("""\b(?:memberId|identity|displayName|initials|EncounterPresentDto|isGuest)\b""").containsMatchIn(it) &&
                                !it.contains("person.memberId") &&
                                !it.contains("memberId")
                        }.shouldBeEmpty()
                }
            }
            // the overview is no icon button: it does not use the icon-only factory
            codeLines(
                mapFiles().first { it.name == "EncounterMiniMap.kt" },
            ).filter { it.contains("encounterControlButton(") }.shouldBeEmpty()
        }

        test("V1.9.359: the sentences of a jump come only from EncounterVocabulary (the profile word lives there and nowhere else)") {
            listOf("EncounterMap.kt", "EncounterMapView.kt", "EncounterMapJumpMenu.kt", "EncounterMiniMap.kt").forEach { name ->
                val code = codeLines(mapFiles().first { it.name == name })
                withClue(name) {
                    code
                        .filter {
                            Regex(
                                """gettext\("(?:Sie stehen jetzt|Dort ist gerade|Eingang|Podium|Kanzel|Mitte|Stehtisch|Tafel)""",
                            ).containsMatchIn(it)
                        }.shouldBeEmpty()
                }
            }
            val vocabulary = codeLines(encounterFiles().first { it.name == "EncounterVocabulary.kt" }).joinToString("\n")
            listOf(
                "Sie stehen jetzt am Eingang.",
                "Sie stehen jetzt an Stehtisch %1.",
                "Sie stehen jetzt an Tafel %1.",
                "Dort ist gerade kein Platz frei.",
            ).forEach {
                vocabulary shouldContain it
            }
        }
        // ── V1.9.360 canvas path (Pixi.js) ────────────────────────────────────────────────────────────────────────
        val canvasPathFiles =
            listOf(
                "EncounterCanvasRenderer.kt",
                "EncounterPixiJs.kt",
                "EncounterPixiLoader.kt",
                "EncounterMapRenderer.kt",
                "EncounterMotion.kt",
            )

        fun canvasCode(name: String): List<String> = codeLines(encounterFiles().first { it.name == name })

        test("V1.9.360: the scan sees every file of the canvas path (not vacuous)") {
            val names = encounterFiles().map { it.name }.toSet()
            canvasPathFiles.forEach { (it in names) shouldBe true }
        }

        test("V1.9.360: the canvas path stores nothing, logs nothing, reports nothing and names nothing") {
            canvasPathFiles.forEach { name ->
                val code = canvasCode(name)
                withClue(name) {
                    code
                        .filter {
                            STORAGE.containsMatchIn(
                                it,
                            ) ||
                                Regex("""\bdocument\.cookie\b|\bcookie\b""").containsMatchIn(it)
                        }.shouldBeEmpty()
                    code
                        .filter {
                            CONSOLE.containsMatchIn(
                                it,
                            ) ||
                                Regex("""\bKotlinLogging\b|\blogger\b|\bprintln\b""").containsMatchIn(it)
                        }.shouldBeEmpty()
                    code
                        .filter {
                            TELEMETRY.containsMatchIn(
                                it,
                            ) ||
                                Regex("""\bXMLHttpRequest\b|\bsendBeacon\b""").containsMatchIn(it)
                        }.shouldBeEmpty()
                    code.filter { EXCEPTION_MESSAGE.containsMatchIn(it) }.shouldBeEmpty()
                    // no name channel on the canvas element: no title, no aria-label, no data attribute
                    code
                        .filter {
                            Regex("""\btitle\b|"aria-label"|\bdataset\b|setAttribute\("data-""").containsMatchIn(it)
                        }.shouldBeEmpty()
                    code.filter { it.contains("untrustedContent(") || it.contains("untrustedDiv(") }.shouldBeEmpty()
                }
            }
        }

        test("V1.9.360: Pixi is imported in exactly one place (the lazy loader) and never as a static @JsModule of jsMain") {
            val clientRoot = ENCOUNTER_DIR.parentFile.parentFile.parentFile.parentFile.parentFile.parentFile
            val allMainFiles = clientRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            (allMainFiles.size > 100) shouldBe true
            val staticModule =
                allMainFiles.filter { file ->
                    file.readLines().filterNot { isCommentLine(it) }.any { it.contains("JsModule") && it.contains("pixi") }
                }
            staticModule.map { it.name }.shouldBeEmpty()
            val importers =
                allMainFiles.filter { file ->
                    file.readLines().filterNot { isCommentLine(it) }.any { Regex("""import\(\s*['"]pixi\.js""").containsMatchIn(it) }
                }
            importers.map { it.name } shouldBe listOf("EncounterPixiLoader.kt")
            // the unsafe-eval polyfill comes first in the very same chain
            val loader = canvasCode("EncounterPixiLoader.kt").joinToString("\n")
            (loader.indexOf("pixi.js/unsafe-eval") in 0 until loader.indexOf("import('pixi.js')")) shouldBe true
        }

        test("V1.9.360: the canvas is a picture only -- aria-hidden, no pointer events, Pixi events and accessibility switched off") {
            val renderer = canvasCode("EncounterCanvasRenderer.kt").joinToString("\n")
            renderer shouldContain "setAttribute(\"aria-hidden\", \"true\")"
            renderer shouldContain "pointer-events"
            val pixi = canvasCode("EncounterPixiJs.kt").joinToString("\n")
            pixi shouldContain "accessibilityOptions"
            pixi shouldContain "enabledByDefault = false"
            pixi shouldContain "activateOnTab = false"
            pixi shouldContain "eventMode = \"none\""
            pixi shouldContain "autoStart = false"
            pixi shouldContain "hello = false"
        }

        test("V1.9.366: the knock code stores nothing, logs nothing, reports nothing and keeps the request id out of any address") {
            val code = codeLines(encounterFiles().first { it.name == "EncounterKnock.kt" }).joinToString("\n")
            listOf(
                "localStorage",
                "sessionStorage",
                "console.",
                "document.title",
                ".message",
                "fetch(",
                "innerHTML",
                "rich = true",
            ).forEach {
                code.contains(it) shouldBe false
            }
            // no encounter file builds a URL, a hash or a history entry out of a request id
            encounterFiles().forEach { file ->
                codeLines(file).filter { it.contains("requestId") }.forEach { line ->
                    listOf("location", "hash", "history.", "pushState", "href").forEach { word ->
                        withClue("${file.name}: $line") { line.contains(word) shouldBe false }
                    }
                }
            }
        }

        test("V1.9.366: the knock UI lives in the table view only, never in the map files, and shows initials, not names") {
            mapFiles().forEach { file -> codeLines(file).joinToString("\n").contains("knock", ignoreCase = true) shouldBe false }
            codeLines(encounterFiles().first { it.name == "EncounterKnock.kt" }).joinToString("\n").contains("displayName") shouldBe false
        }
    })
