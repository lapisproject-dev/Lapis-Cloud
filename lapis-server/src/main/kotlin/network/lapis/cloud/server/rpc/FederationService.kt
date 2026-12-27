package network.lapis.cloud.server.rpc
import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.FederationActorKeyTable
import network.lapis.cloud.server.db.generated.FederationRelationshipTable
import network.lapis.cloud.server.federation.Activity
import network.lapis.cloud.server.federation.DefaultFederationTransport
import network.lapis.cloud.server.federation.FEDERATION_ACTOR_KEY_ID
import network.lapis.cloud.server.federation.FEDERATION_JSON
import network.lapis.cloud.server.federation.FederationConfig
import network.lapis.cloud.server.federation.FederationRelationshipStore
import network.lapis.cloud.server.federation.FederationTransport
import network.lapis.cloud.server.federation.FederationUri
import network.lapis.cloud.server.federation.NormalizedFederationUri
import network.lapis.cloud.server.federation.SigningKeyFingerprint
import network.lapis.cloud.server.federation.TrustAnchorConfig
import network.lapis.cloud.server.federation.TrustAnchorPoolStore
import network.lapis.cloud.server.federation.UnsafeFederationUrlException
import network.lapis.cloud.server.federation.activityIdObject
import network.lapis.cloud.server.federation.actorUriObject
import network.lapis.cloud.server.federation.federationRefusal
import network.lapis.cloud.server.federation.recordFederationAudit
import network.lapis.cloud.server.federation.requireSafeFederationUrl
import network.lapis.cloud.server.security.AdminActionRateLimiter
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.SessionStepUpGate
import network.lapis.cloud.server.security.StepUpGate
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.FederationActorDto
import network.lapis.cloud.shared.domain.FederationEventType
import network.lapis.cloud.shared.domain.FederationRelationshipDirection
import network.lapis.cloud.shared.domain.FederationRelationshipDto
import network.lapis.cloud.shared.domain.FederationRelationshipEventDto
import network.lapis.cloud.shared.domain.FederationRelationshipPageDto
import network.lapis.cloud.shared.domain.FederationRelationshipStatus
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.rpc.FederationRefusalCode
import network.lapis.cloud.shared.rpc.IFederationService
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.StepUpRequiredException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.net.InetAddress
import java.net.URI
import kotlin.uuid.Uuid

private const val MAX_RELATIONSHIP_PAGE = 500
private const val FINGERPRINT_GROUP = 4

/**
 * V0.8.1 Federation-Grundgerüst RPC surface -- see [IFederationService] KDoc and
 * `24-federation.kuml.kts` file header for the full fachlich model. Every method is ADMIN-only. V1.9.403 ("federation administration"):
 * the remote address is normalised and checked, ending a relationship needs a password confirmation, every state change is audited and no
 * refusal names a host or an address. See `docs/architecture/federation-administration.adoc`.
 *
 * **Outbound Activity delivery is best-effort and happens OUTSIDE any DB `transaction {}`** --
 * mirrors [PriceOracleService]'s own "network fan-out never holds a DB connection open" ordering
 * discipline. A remote server being unreachable never prevents the local relationship row from
 * reflecting this server's own intent (see each method's KDoc in [IFederationService]).
 */
class FederationService
    internal constructor(
        private val call: ApplicationCall,
        private val transport: FederationTransport,
        private val stepUpGate: StepUpGate,
        private val followLimiter: AdminActionRateLimiter,
        private val resolve: (String) -> Array<InetAddress>,
    ) : IFederationService {
        constructor(call: ApplicationCall) : this(
            call = call,
            transport = DefaultFederationTransport,
            stepUpGate = SessionStepUpGate(),
            followLimiter = AdminActionRateLimiter.federationFollow,
            resolve = InetAddress::getAllByName,
        )

        override suspend fun getLocalActor(): FederationActorDto {
            requireAdmin()
            return transaction {
                val row = loadLocalActorKeyRow()
                val publicKeyPem = row[FederationActorKeyTable.publicKeyPem]
                FederationActorDto(
                    actorUri = row[FederationActorKeyTable.actorUri],
                    publicKeyPem = publicKeyPem,
                    createdAt = row[FederationActorKeyTable.createdAt],
                    publicKeyFingerprintSha256 = SigningKeyFingerprint.of(publicKeyPem).chunked(FINGERPRINT_GROUP).joinToString(" "),
                    trustAnchorEntityUri = TrustAnchorConfig.entityUri.takeIf { TrustAnchorPoolStore.listAll().isNotEmpty() },
                )
            }
        }

        override suspend fun listFederationRelationships(
            status: FederationRelationshipStatus?,
            direction: FederationRelationshipDirection?,
            limit: Int,
        ): FederationRelationshipPageDto {
            requireAdmin()
            val capped = limit.coerceIn(1, MAX_RELATIONSHIP_PAGE)
            return transaction {
                val rows = FederationRelationshipStore.list(status = status, direction = direction, limit = capped + 1)
                FederationRelationshipPageDto(
                    items = with(FederationRelationshipStore) { rows.take(capped).map { it.toRelationshipDto() } },
                    truncated = rows.size > capped,
                )
            }
        }

        override suspend fun countPendingInbound(): Int {
            requireAdmin()
            return transaction { FederationRelationshipStore.countPendingInbound() }
        }

        override suspend fun getFederationRelationship(id: String): FederationRelationshipDto {
            requireAdmin()
            val uuid = id.toRelationshipUuidOrThrow()
            return transaction { loadDto(uuid) }
        }

        override suspend fun listFederationEvents(relationshipId: String): List<FederationRelationshipEventDto> {
            requireAdmin()
            val uuid = relationshipId.toRelationshipUuidOrThrow()
            return transaction {
                FederationRelationshipStore.findById(id = uuid) ?: throw NotFoundException("Federation relationship $uuid not found")
                with(FederationRelationshipStore) { FederationRelationshipStore.listEvents(relationshipId = uuid).map { it.toEventDto() } }
            }
        }

        override suspend fun initiateFollow(remoteActorUri: String): FederationRelationshipDto {
            val current = requireAdmin()
            val requested = checkedTarget(remoteActorUri)
            if (!followLimiter.tryAcquire(
                    action = "follow",
                    memberId = current.memberId,
                )
            ) {
                throw federationRefusal(FederationRefusalCode.RATE_LIMITED)
            }
            try {
                requireSafeFederationUrl(urlString = requested.value, resolve = resolve)
            } catch (e: UnsafeFederationUrlException) {
                throw federationRefusal(e.reason)
            }
            transaction { requireNoOpenRelationship(requested) }

            val remoteActor = transport.fetchActor(requested.value) ?: throw federationRefusal(FederationRefusalCode.UNREACHABLE)
            val actorId = FederationUri.normalizeOrNull(remoteActor.id)
            if (actorId == null || actorId.value != requested.value) throw federationRefusal(FederationRefusalCode.ACTOR_MISMATCH)
            val inbox = FederationUri.normalizeOrNull(remoteActor.inbox)
            if (inbox == null || inbox.hostAscii != requested.hostAscii) {
                throw federationRefusal(FederationRefusalCode.INBOX_FOREIGN_HOST)
            }
            // The remote's OWN spelling of its id is stored: it is what its later Accept/Reject name as their actor. It equals the requested
            // address in canonical spelling (checked above).
            val storedActorUri = remoteActor.id

            val actorKeyRow = transaction { loadLocalActorKeyRow() }
            val activityId = newActivityId()
            val activity =
                Activity(
                    id = activityId,
                    type = "Follow",
                    actor = FederationConfig.actorUri,
                    activityObject = actorUriObject(storedActorUri),
                )
            val activityJson = FEDERATION_JSON.encodeToString(Activity.serializer(), activity)
            deliver(inboxUri = remoteActor.inbox, activityJson = activityJson, actorKeyRow = actorKeyRow)

            val now = nowLocalDateTime()
            return transaction {
                // Authoritative check (the pre-check above is only a fast path avoiding a wasted network fetch) -- see
                // FederationRelationshipStore.upsertByRemoteActorUri KDoc for why this is an upsert, not a plain insert.
                val id =
                    FederationRelationshipStore.upsertByRemoteActorUri(
                        direction = FederationRelationshipDirection.OUTBOUND,
                        remoteActorUri = storedActorUri,
                        remoteInboxUri = remoteActor.inbox,
                        remotePublicKeyPem = remoteActor.publicKey.publicKeyPem,
                        initiatedActivityId = activityId,
                        now = now,
                    ) ?: throw federationRefusal(FederationRefusalCode.DUPLICATE)
                FederationRelationshipStore.recordEvent(
                    relationshipId = id,
                    eventType = FederationEventType.FOLLOW_SENT,
                    activityId = activityId,
                    activityJson = activityJson,
                    now = now,
                )
                audit(
                    current = current,
                    id = id,
                    action = AuditAction.CREATE,
                    after =
                        buildJsonObject {
                            put("status", FederationRelationshipStatus.PENDING.name)
                            put("direction", FederationRelationshipDirection.OUTBOUND.name)
                            put("remoteActorUri", requested.value)
                        },
                )
                loadDto(id)
            }
        }

        override suspend fun acceptInboundFollow(relationshipId: String): FederationRelationshipDto =
            respondToInboundFollow(
                relationshipId = relationshipId,
                activityType = "Accept",
                newStatus = FederationRelationshipStatus.ACTIVE,
                eventType = FederationEventType.ACCEPT_SENT,
            )

        override suspend fun rejectInboundFollow(relationshipId: String): FederationRelationshipDto =
            respondToInboundFollow(
                relationshipId = relationshipId,
                activityType = "Reject",
                newStatus = FederationRelationshipStatus.REJECTED,
                eventType = FederationEventType.REJECT_SENT,
            )

        override suspend fun undoRelationship(relationshipId: String): FederationRelationshipDto {
            val current = requireAdmin()
            val uuid = relationshipId.toRelationshipUuidOrThrow()
            val row = transaction { requireEndable(uuid) }
            requireStepUp(current = current, purpose = StepUpPurpose.FEDERATION_RELATIONSHIP_END, subject = uuid.toString())
            val fromStatus = row[FederationRelationshipTable.status]
            val direction = row[FederationRelationshipTable.direction]
            val actorKeyRow = transaction { loadLocalActorKeyRow() }

            val activityId = newActivityId()
            val activity =
                Activity(
                    id = activityId,
                    type = "Undo",
                    actor = FederationConfig.actorUri,
                    activityObject = activityIdObject(row[FederationRelationshipTable.initiatedActivityId]),
                )
            val activityJson = FEDERATION_JSON.encodeToString(Activity.serializer(), activity)

            // Best-effort -- "we no longer trust them" must not depend on their reachability. Deliberately OUTSIDE any transaction/lock; the
            // compare-and-swap below catches a concurrent decision landing during this network round-trip.
            deliver(inboxUri = row[FederationRelationshipTable.remoteInboxUri], activityJson = activityJson, actorKeyRow = actorKeyRow)

            val now = nowLocalDateTime()
            return transaction {
                val applied =
                    FederationRelationshipStore.updateStatusIfCurrently(
                        id = uuid,
                        expectedStatus = fromStatus,
                        newStatus = FederationRelationshipStatus.UNDONE,
                        now = now,
                    )
                if (!applied) throw federationRefusal(FederationRefusalCode.NOT_ALLOWED_STATE)
                FederationRelationshipStore.recordEvent(
                    relationshipId = uuid,
                    eventType = FederationEventType.UNDO_SENT,
                    activityId = activityId,
                    activityJson = activityJson,
                    now = now,
                )
                audit(
                    current = current,
                    id = uuid,
                    action = AuditAction.VOID,
                    after =
                        buildJsonObject {
                            put("fromStatus", fromStatus.name)
                            put("direction", direction.name)
                        },
                )
                loadDto(uuid)
            }
        }

        private suspend fun respondToInboundFollow(
            relationshipId: String,
            activityType: String,
            newStatus: FederationRelationshipStatus,
            eventType: FederationEventType,
        ): FederationRelationshipDto {
            val current = requireAdmin()
            val uuid = relationshipId.toRelationshipUuidOrThrow()

            val row =
                transaction {
                    // forUpdate=true -- see FederationRelationshipStore KDoc "Concurrency" point 1.
                    val r =
                        FederationRelationshipStore.findById(id = uuid, forUpdate = true)
                            ?: throw NotFoundException("Federation relationship $uuid not found")
                    if (r[FederationRelationshipTable.direction] != FederationRelationshipDirection.INBOUND ||
                        r[FederationRelationshipTable.status] != FederationRelationshipStatus.PENDING
                    ) {
                        throw federationRefusal(FederationRefusalCode.NOT_ALLOWED_STATE)
                    }
                    r
                }
            val actorKeyRow = transaction { loadLocalActorKeyRow() }

            val activityId = newActivityId()
            val activity =
                Activity(
                    id = activityId,
                    type = activityType,
                    actor = FederationConfig.actorUri,
                    activityObject = activityIdObject(row[FederationRelationshipTable.initiatedActivityId]),
                )
            val activityJson = FEDERATION_JSON.encodeToString(Activity.serializer(), activity)

            // Best-effort, deliberately outside any transaction/lock -- see undoRelationship.
            deliver(inboxUri = row[FederationRelationshipTable.remoteInboxUri], activityJson = activityJson, actorKeyRow = actorKeyRow)

            val now = nowLocalDateTime()
            return transaction {
                val applied =
                    FederationRelationshipStore.updateStatusIfCurrently(
                        id = uuid,
                        expectedStatus = FederationRelationshipStatus.PENDING,
                        newStatus = newStatus,
                        now = now,
                    )
                if (!applied) throw federationRefusal(FederationRefusalCode.NOT_ALLOWED_STATE)
                FederationRelationshipStore.recordEvent(
                    relationshipId = uuid,
                    eventType = eventType,
                    activityId = activityId,
                    activityJson = activityJson,
                    now = now,
                )
                audit(
                    current = current,
                    id = uuid,
                    action = AuditAction.UPDATE,
                    after =
                        buildJsonObject {
                            put("status", newStatus.name)
                            put("direction", FederationRelationshipDirection.INBOUND.name)
                        },
                )
                loadDto(uuid)
            }
        }

        private suspend fun requireAdmin(): CurrentMember {
            val current = resolveCurrentMember(call)
            current.requireRole(AccountRole.ADMIN)
            return current
        }

        private fun requireStepUp(
            current: CurrentMember,
            purpose: StepUpPurpose,
            subject: String,
        ) {
            if (!stepUpGate.consume(
                    call = call,
                    memberId = current.memberId,
                    purpose = purpose,
                    subject = subject,
                )
            ) {
                throw StepUpRequiredException(purpose = purpose.name)
            }
        }

        /** The address an administrator typed, normalised; refused for this server itself. Runs before anything touches the network. */
        private fun checkedTarget(raw: String): NormalizedFederationUri {
            val requested =
                try {
                    FederationUri.normalize(raw = raw, allowPath = true)
                } catch (e: UnsafeFederationUrlException) {
                    throw federationRefusal(e.reason)
                }
            val ownHost = runCatching { URI(FederationConfig.publicBaseUrl).host?.lowercase() }.getOrNull()
            if (requested.hostAscii == ownHost || requested.value == FederationConfig.actorUri) {
                throw federationRefusal(FederationRefusalCode.SELF)
            }
            return requested
        }

        private fun requireNoOpenRelationship(requested: NormalizedFederationUri) {
            val duplicate =
                FederationRelationshipStore.openRemoteActorUris().any {
                    (FederationUri.normalizeOrNull(it)?.value ?: it) == requested.value
                }
            if (duplicate) throw federationRefusal(FederationRefusalCode.DUPLICATE)
        }

        /** `ACTIVE`, or a `PENDING` request of this server (withdraw). */
        private fun requireEndable(id: Uuid): ResultRow {
            val row =
                FederationRelationshipStore.findById(id = id) ?: throw NotFoundException("Federation relationship $id not found")
            val status = row[FederationRelationshipTable.status]
            val ownRequest =
                status == FederationRelationshipStatus.PENDING &&
                    row[FederationRelationshipTable.direction] == FederationRelationshipDirection.OUTBOUND
            if (status != FederationRelationshipStatus.ACTIVE && !ownRequest) {
                throw federationRefusal(FederationRefusalCode.NOT_ALLOWED_STATE)
            }
            return row
        }

        private fun loadDto(id: Uuid): FederationRelationshipDto {
            val row = FederationRelationshipStore.findById(id = id) ?: throw NotFoundException("Federation relationship $id not found")
            return with(FederationRelationshipStore) { row.toRelationshipDto() }
        }

        private fun audit(
            current: CurrentMember,
            id: Uuid,
            action: AuditAction,
            after: JsonObject,
        ) = recordFederationAudit(
            actor = current,
            entityType = AuditEntityType.FEDERATION_RELATIONSHIP,
            entityId = id,
            action = action,
            after = after,
        )

        private fun loadLocalActorKeyRow(): ResultRow =
            FederationActorKeyTable
                .selectAll()
                .where { FederationActorKeyTable.id eq FEDERATION_ACTOR_KEY_ID }
                .singleOrNull()
                ?: throw NotFoundException("FederationActorKey row $FEDERATION_ACTOR_KEY_ID not found -- provisioning missing?")

        private suspend fun deliver(
            inboxUri: String,
            activityJson: String,
            actorKeyRow: ResultRow,
        ) = transport.deliver(
            inboxUri = inboxUri,
            activityJson = activityJson,
            actorUri = actorKeyRow[FederationActorKeyTable.actorUri],
            privateKeyPem = actorKeyRow[FederationActorKeyTable.privateKeyPem],
        )

        private fun newActivityId(): String = "${FederationConfig.actorUri}/activities/${Uuid.random()}"

        private fun nowLocalDateTime(): LocalDateTime = DbClock.nowLocalDateTime()

        private fun String.toRelationshipUuidOrThrow(): Uuid =
            runCatching { Uuid.parse(this) }.getOrElse { throw NotFoundException("Invalid id") }
    }
