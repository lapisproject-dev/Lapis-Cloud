package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.audit.AuditChainVerifier
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

private fun JsonObject.sequence(): Long = getValue("sequence_number").jsonPrimitive.content.toLong()

private fun JsonObject.withValue(
    column: String,
    value: JsonPrimitive,
) = JsonObject(this + (column to value))

/** V1.9.395 (REL-09): the audit chain across a restore -- lagging state repaired, everything else refused before the first write. */
abstract class RestoreAuditChainScenarios(
    postgres: Boolean,
) : FunSpec({
        lateinit var source: WaveDatabase
        lateinit var admin: network.lapis.cloud.server.security.CurrentMember
        lateinit var bundle: java.io.File
        lateinit var second: String

        beforeSpec {
            source = newWaveDatabase(postgres)
            admin = seedWaveAdmin(source.database)
            recordAudit(database = source.database, actor = admin, note = "one")
            recordAudit(database = source.database, actor = admin, note = "two")
            recordAudit(database = source.database, actor = admin, note = "three")
            bundle = exportBundle(database = source.database, actor = admin)
            second =
                bundleRows(bundle = bundle, table = "audit_log_entry")
                    .single { it.sequence() == 2L }
                    .getValue("entry_hash")
                    .jsonPrimitive.content
        }
        afterSpec { source.close() }

        fun laggingState(input: java.io.File) =
            rewriteBundle(bundle = input, table = "audit_log_chain_state") { rows ->
                listOf(
                    rows
                        .single()
                        .withValue(column = "last_sequence_number", value = JsonPrimitive(2))
                        .withValue(column = "last_entry_hash", value = JsonPrimitive(second)),
                )
            }

        listOf(null, 2).forEach { format ->
            test("a bundle with a lagging chain state restores and is advanced (format ${format ?: "current"})") {
                var lagging = laggingState(bundle)
                if (format != null) {
                    lagging = asFormatTwo(lagging)
                }
                val target = newWaveDatabase(postgres)
                try {
                    val result = restoreService(database = target.database).restore(actor = admin, bundleFile = lagging)
                    result.warnings.filter { "audit chain state advanced from 2 to 3" in it } shouldHaveSize 1
                    recordAudit(database = target.database, actor = admin, note = "after restore")
                    transaction(target.database) {
                        val chain = AuditChainVerifier.verifyAll()
                        chain.valid shouldBe true
                        chain.headSequenceNumber shouldBe 4L
                        AuditChainVerifier.readChainState().lastSequenceNumber shouldBe 4L
                    }
                } finally {
                    target.close()
                }
            }
        }

        test("a lagging state together with a carpool exchange switched on: the reset entry is appended after the reconciliation") {
            val withCarpool =
                rewriteBundle(bundle = laggingState(bundle), table = "organization_settings") { rows ->
                    listOf(rows.single().withValue(column = "carpool_federation_enabled", value = JsonPrimitive(true)))
                }
            val target = newWaveDatabase(postgres)
            try {
                restoreService(database = target.database).restore(actor = admin, bundleFile = withCarpool)
                transaction(target.database) {
                    val chain = AuditChainVerifier.verifyAll()
                    chain.valid shouldBe true
                    chain.headSequenceNumber shouldBe 4L
                }
            } finally {
                target.close()
            }
        }

        test("running the same restore twice against a target that moved on advances instead of colliding") {
            val target = newWaveDatabase(postgres)
            try {
                restoreService(database = target.database).restore(actor = admin, bundleFile = bundle)
                recordAudit(database = target.database, actor = admin, note = "target only")
                val again =
                    restoreService(
                        database = target.database,
                    ).restore(actor = admin, bundleFile = bundle, allowNonEmptyTarget = true)
                again.warnings.filter { "audit chain state advanced from 3 to 4" in it } shouldHaveSize 1
                recordAudit(database = target.database, actor = admin, note = "next")
                transaction(target.database) { AuditChainVerifier.verifyAll().headSequenceNumber } shouldBe 5L
            } finally {
                target.close()
            }
        }

        val tampered: List<Pair<String, (java.io.File) -> java.io.File>> =
            listOf(
                "changed snapshot" to { b ->
                    rewriteBundle(bundle = b, table = "audit_log_entry") { rows ->
                        rows.map {
                            if (it.sequence() ==
                                2L
                            ) {
                                it.withValue(column = "after_snapshot", value = JsonPrimitive("forged"))
                            } else {
                                it
                            }
                        }
                    }
                },
                "changed entry hash" to { b ->
                    rewriteBundle(bundle = b, table = "audit_log_entry") { rows ->
                        rows.map {
                            if (it.sequence() ==
                                3L
                            ) {
                                it.withValue(column = "entry_hash", value = JsonPrimitive("0".repeat(64)))
                            } else {
                                it
                            }
                        }
                    }
                },
                "missing middle entry" to
                    { b -> rewriteBundle(bundle = b, table = "audit_log_entry") { rows -> rows.filter { it.sequence() != 2L } } },
                "swapped sequence numbers" to { b ->
                    rewriteBundle(bundle = b, table = "audit_log_entry") { rows ->
                        rows.map {
                            when (it.sequence()) {
                                2L -> it.withValue(column = "sequence_number", value = JsonPrimitive(3))
                                3L -> it.withValue(column = "sequence_number", value = JsonPrimitive(2))
                                else -> it
                            }
                        }
                    }
                },
                "newest entry removed while the state is ahead" to { b ->
                    rewriteBundle(bundle = b, table = "audit_log_entry") { rows -> rows.filter { it.sequence() != 3L } }
                },
                "wrong state hash" to { b ->
                    rewriteBundle(bundle = b, table = "audit_log_chain_state") { rows ->
                        listOf(rows.single().withValue(column = "last_entry_hash", value = JsonPrimitive("f".repeat(64))))
                    }
                },
            )
        tampered.forEach { (label, tamper) ->
            test("tampered bundle ($label) is refused with nothing written") {
                val target = newWaveDatabase(postgres)
                try {
                    val failure =
                        runCatching {
                            restoreService(database = target.database).restore(actor = admin, bundleFile = tamper(bundle))
                        }.exceptionOrNull()
                    (failure is IncompatibleBundleException) shouldBe true
                    failure!!.message!! shouldContain "audit chain"
                    countRows(database = target.database, table = "member") shouldBe 0L
                    countRows(database = target.database, table = "audit_log_entry") shouldBe 0L
                } finally {
                    target.close()
                }
            }
        }

        fun entryColumn(
            input: java.io.File,
            column: String,
            value: (String) -> String,
        ) = rewriteBundle(bundle = input, table = "audit_log_entry") { rows ->
            rows.map {
                if (it.sequence() == 2L) {
                    it.withValue(column = column, value = JsonPrimitive(value(it.getValue("entry_hash").jsonPrimitive.content)))
                } else {
                    it
                }
            }
        }
        val malformed: List<Pair<String, (java.io.File) -> java.io.File>> =
            listOf(
                "upper case hex" to { b -> entryColumn(input = b, column = "entry_hash", value = { it.uppercase() }) },
                "63 characters" to { b -> entryColumn(input = b, column = "entry_hash", value = { it.dropLast(1) }) },
                "non hex characters" to { b -> entryColumn(input = b, column = "entry_hash", value = { "g" + it.drop(1) }) },
                "empty predecessor hash" to { b -> entryColumn(input = b, column = "previous_entry_hash", value = { "" }) },
                "malformed state hash" to { b ->
                    rewriteBundle(bundle = b, table = "audit_log_chain_state") { rows ->
                        listOf(rows.single().withValue(column = "last_entry_hash", value = JsonPrimitive("F".repeat(64))))
                    }
                },
            )
        malformed.forEach { (label, tamper) ->
            test("a malformed hash ($label) is refused with nothing written and without quoting a hash") {
                val target = newWaveDatabase(postgres)
                try {
                    val failure =
                        runCatching {
                            restoreService(database = target.database).restore(actor = admin, bundleFile = tamper(bundle))
                        }.exceptionOrNull()
                    (failure is IncompatibleBundleException) shouldBe true
                    failure!!.message!! shouldContain "malformed"
                    Regex("[0-9a-fA-F]{32}").containsMatchIn(failure.message!!) shouldBe false
                    countRows(database = target.database, table = "member") shouldBe 0L
                    countRows(database = target.database, table = "audit_log_entry") shouldBe 0L
                } finally {
                    target.close()
                }
            }
        }

        test("the pre-flight and the database verification agree on the same data") {
            java.util.zip.ZipFile(bundle).use { zip ->
                val manifest =
                    kotlinx.serialization.json.Json.decodeFromString(
                        BackupManifest.serializer(),
                        zip.getInputStream(zip.getEntry(MANIFEST_ENTRY_NAME)).readBytes().toString(Charsets.UTF_8),
                    )
                BundleAuditChainPreflight.check(zip = zip, manifest = manifest) shouldBe BundleChainVerdict.CONSISTENT
            }
            transaction(source.database) { AuditChainVerifier.verifyAll().valid } shouldBe true
        }
    })
