package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * V1.9.388 (SEC-01) tripwire: every registered section is classified for the export an administrator makes about someone else.
 * METADATA_ONLY sections override `exportForThirdParty` and return counts/metadata (the private communication and notes of the person);
 * SAME_AS_SELF sections are deliberately the same: published, shared or administrative data that an administrator sees in the app anyway.
 * A new section (new contributor) fails this test until it is classified on purpose.
 */
class DsgvoThirdPartyExportTripwireTest :
    FunSpec({
        val metadataOnly =
            setOf(
                "communication", // direct messages, attachments, blocks: counts and instants only
                "groupChats", // own chat texts: count per group; reports: count
                "carpool", // private ride messages: count
                "memberFinder", // free-text note of an incoming request withheld
                "mcp", // text of agent drafts withheld
                "meetingPreparationNotes", // always a count only
                "decisionPaths", // V1.9.402 own rows only, ids and states, never the other side of a proxy
                "notifications", // V1.9.396 own switches, meeting answers, notice ledger: counts only
            )
        val sameAsSelf =
            setOf(
                "accounting",
                "activism",
                "agendaItemAttachments",
                "agreementTexts",
                "aiAssistant",
                "apiKeys",
                "articles",
                "attachedImages",
                "auction",
                "auditLog",
                "backupOperations",
                "bank-account-fints",
                "boardMembership",
                "bulletinBoard",
                "conference",
                "conferenceBackgrounds",
                "contributionRelief",
                "contributions",
                "crm",
                "crowdfunding",
                "documents",
                "dsgvoCompliance",
                "dunning",
                "elections",
                "encounterSpace",
                "eventCapture",
                "events",
                "foundation",
                "governance",
                "keycloak_login",
                "ltrLedger",
                "lupabbSync",
                "mailOutbox",
                "meetingMinorityRequests",
                "meeting-reward",
                "memberCard",
                "memberFamily",
                "memberHonors",
                "memberNationality",
                "memberPhoto",
                "memberPublicBio",
                "memberStatusHistory",
                "motionAttachments",
                "oidc_guest_federation",
                "openItems",
                "partyReport",
                "payments",
                "peerTransfer",
                "politician",
                "polls",
                "postalMail",
                "priceOracleConversions",
                "privilegedActions",
                "publicRankingConsent",
                "pushDevices",
                "regionalChapter",
                "registration",
                "roomPolls",
                "sessions",
                "social_network",
                "systemic_consensus",
                "tenders",
                "travelExpenses",
                "vat",
                "volunteerAllowances",
                "webhookEndpoints",
            )

        test("every registered section is classified exactly once") {
            val registered = PersonalDataRegistry.contributors.map { it.sectionKey }.toSet()
            (metadataOnly intersect sameAsSelf) shouldBe emptySet()
            registered shouldBe (metadataOnly + sameAsSelf)
        }

        test("the metadata-only sections really override the third-party export") {
            val byKey = PersonalDataRegistry.contributors.associateBy { it.sectionKey }
            for (key in metadataOnly) {
                val contributor = byKey.getValue(key)
                val overrides =
                    contributor.javaClass.declaredMethods.any { it.name == "exportForThirdParty" || it.name == "exportMemberForThirdParty" }
                // meetingPreparationNotes is a count only in both variants and needs no override.
                if (key != "meetingPreparationNotes") overrides shouldBe true
            }
        }
    })
