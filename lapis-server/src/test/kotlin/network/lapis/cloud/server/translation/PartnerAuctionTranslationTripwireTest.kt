package network.lapis.cloud.server.translation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import java.io.File

/**
 * V1.9.351 (T5c) -- source scan: every function of the received store that deletes or updates a hint also goes through
 * [PartnerAuctionTranslationCleanup], and nothing else names the `PARTNER_AUCTION` content type.
 */
class PartnerAuctionTranslationTripwireTest :
    FunSpec({
        val root =
            listOf(File("src/main/kotlin/network/lapis/cloud/server"), File("lapis-server/src/main/kotlin/network/lapis/cloud/server"))
                .first { it.isDirectory }

        fun code(file: File): String =
            file
                .readText()
                .lines()
                .filterNot {
                    it.trim().startsWith("*") ||
                        it.trim().startsWith("/*") ||
                        it.trim().startsWith("//")
                }.joinToString("\n")

        test("every function of AuctionReceivedStore that deletes or updates a hint calls the cleanup") {
            val store = code(File(root, "auction/federation/AuctionReceivedStore.kt"))
            val functions = store.split(Regex("""\n    (?=(private |internal )?fun )"""))
            val writing = functions.filter { Regex("""AuctionReceivedHintTable\s*\.\s*(deleteWhere|update)\b""").containsMatchIn(it) }
            writing.size shouldBeGreaterThanOrEqual 4
            writing
                .filterNot { "PartnerAuctionTranslationCleanup." in it || "droppedTranslation(" in it }
                .map { it.substringBefore('\n') }
                .shouldBeEmpty()
        }

        test("only the service and the cleanup name TranslatableContentType.PARTNER_AUCTION") {
            val allowed =
                setOf(
                    "translation/TranslationService.kt",
                    "translation/PartnerAuctionTranslationCleanup.kt",
                    "translation/TranslationModel.kt",
                    "translation/ContentTranslationStore.kt",
                )
            root
                .walkTopDown()
                .filter { it.extension == "kt" && "TranslatableContentType.PARTNER_AUCTION" in code(it) }
                .map { it.relativeTo(root).invariantSeparatorsPath }
                .filterNot { it in allowed }
                .toList()
                .shouldBeEmpty()
        }
    })
