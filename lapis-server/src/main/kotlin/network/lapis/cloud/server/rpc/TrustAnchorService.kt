package network.lapis.cloud.server.rpc
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.TrustAnchorPoolMemberTable
import network.lapis.cloud.server.db.generated.TrustAnchorSigningKeyTable
import network.lapis.cloud.server.db.generated.TrustedExternalAnchorTable
import network.lapis.cloud.server.federation.FederationUri
import network.lapis.cloud.server.federation.NormalizedFederationUri
import network.lapis.cloud.server.federation.OneHopResolution
import network.lapis.cloud.server.federation.OneHopResolver
import network.lapis.cloud.server.federation.TrustAnchorEventStore
import network.lapis.cloud.server.federation.TrustAnchorKeyMaterial
import network.lapis.cloud.server.federation.TrustAnchorPoolStore
import network.lapis.cloud.server.federation.TrustAnchorResolver
import network.lapis.cloud.server.federation.TrustAnchorSigningKeyStore
import network.lapis.cloud.server.federation.TrustedAnchorStore
import network.lapis.cloud.server.federation.UnsafeFederationUrlException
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
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.domain.TrustAnchorEventDto
import network.lapis.cloud.shared.domain.TrustAnchorEventType
import network.lapis.cloud.shared.domain.TrustAnchorPoolMemberDto
import network.lapis.cloud.shared.domain.TrustAnchorSigningKeyDto
import network.lapis.cloud.shared.domain.TrustAnchorSigningKeyStatus
import network.lapis.cloud.shared.domain.TrustChainReason
import network.lapis.cloud.shared.domain.TrustChainResolutionDto
import network.lapis.cloud.shared.domain.TrustedExternalAnchorDto
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.FederationRefusalCode
import network.lapis.cloud.shared.rpc.ITrustAnchorService
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.StepUpRequiredException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.net.InetAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/** V1.9.403: the most home servers one pool may hold / the most external anchors that may be trusted. */
internal const val MAX_TRUST_ANCHOR_POOL_MEMBERS = 1000
internal const val MAX_TRUSTED_ANCHORS = 20

private val TRUST_CHAIN_TIMEOUT: Duration = 20.seconds

/**
 * V0.8.3 Trust-Anchor-Governance RPC surface -- see [ITrustAnchorService] KDoc and
 * `26-trust-anchor.kuml.kts` file header for the full fachlich model. Every method is ADMIN-only,
 * same tier as [FederationService]. V1.9.403: rotating, revoking and removing need a password confirmation, every change is audited, addresses
 * are normalised and bounded, and the trust chain check is rate limited and time limited.
 *
 * **Lock-out rule**: there is exactly one `ACTIVE` signing key; revoking it creates a replacement in the same transaction, and the transaction
 * rolls back if that invariant does not hold at its end.
 */
class TrustAnchorService
    internal constructor(
        private val call: ApplicationCall,
        private val stepUpGate: StepUpGate,
        private val resolver: OneHopResolver,
        private val chainLimiter: AdminActionRateLimiter,
        private val resolve: (String) -> Array<InetAddress>,
        private val chainTimeout: Duration,
        private val poolLimit: Int = MAX_TRUST_ANCHOR_POOL_MEMBERS,
        private val anchorLimit: Int = MAX_TRUSTED_ANCHORS,
    ) : ITrustAnchorService {
        constructor(call: ApplicationCall) : this(
            call = call,
            stepUpGate = SessionStepUpGate(),
            resolver = TrustAnchorResolver,
            chainLimiter = AdminActionRateLimiter.trustChain,
            resolve = InetAddress::getAllByName,
            chainTimeout = TRUST_CHAIN_TIMEOUT,
        )

        override suspend fun listSigningKeys(): List<TrustAnchorSigningKeyDto> {
            requireAdmin()
            return transaction {
                with(TrustAnchorSigningKeyStore) { TrustAnchorSigningKeyStore.listAll().map { it.toDto() } }
            }
        }

        override suspend fun rotateSigningKey(): TrustAnchorSigningKeyDto {
            val current = requireAdmin()
            requireStepUp(current = current, purpose = StepUpPurpose.FEDERATION_KEY_ROTATE, subject = null)
            val now = nowLocalDateTime()
            return transaction {
                // forUpdate=true -- see TrustAnchorSigningKeyStore KDoc "Concurrency".
                val activeRow =
                    TrustAnchorSigningKeyStore.findActive(forUpdate = true)
                        ?: throw ConflictException("No ACTIVE Trust-Anchor signing key found -- provisioning missing?")
                TrustAnchorSigningKeyStore.retire(id = activeRow[TrustAnchorSigningKeyTable.id], now = now)
                val newKid = TrustAnchorKeyMaterial.insertNewKey(status = TrustAnchorSigningKeyStatus.ACTIVE, now = now)
                TrustAnchorEventStore.record(eventType = TrustAnchorEventType.KEY_ROTATED, subject = newKid, now = now)
                val newRow = TrustAnchorSigningKeyStore.findByKid(kid = newKid)!!
                auditKey(current = current, row = newRow, action = AuditAction.CREATE, status = TrustAnchorSigningKeyStatus.ACTIVE)
                auditKey(current = current, row = activeRow, action = AuditAction.UPDATE, status = TrustAnchorSigningKeyStatus.RETIRED)
                requireOneActiveKey()
                with(TrustAnchorSigningKeyStore) { newRow.toDto() }
            }
        }

        override suspend fun revokeSigningKey(kid: String): TrustAnchorSigningKeyDto {
            val current = requireAdmin()
            transaction { requireRevocable(kid = kid, forUpdate = false) }
            requireStepUp(current = current, purpose = StepUpPurpose.FEDERATION_KEY_REVOKE, subject = kid)
            val now = nowLocalDateTime()
            return transaction {
                // forUpdate=true -- see TrustAnchorSigningKeyStore KDoc "Concurrency".
                val target = requireRevocable(kid = kid, forUpdate = true)
                val wasActive = target[TrustAnchorSigningKeyTable.status] == TrustAnchorSigningKeyStatus.ACTIVE
                TrustAnchorSigningKeyStore.revokeRow(id = target[TrustAnchorSigningKeyTable.id], now = now)
                TrustAnchorEventStore.record(eventType = TrustAnchorEventType.KEY_REVOKED, subject = kid, now = now)
                // This server must always have exactly one ACTIVE signing key to keep functioning as a
                // Trust Anchor -- see ITrustAnchorService.revokeSigningKey KDoc.
                var replacement: String? = null
                if (wasActive) {
                    replacement = TrustAnchorKeyMaterial.insertNewKey(status = TrustAnchorSigningKeyStatus.ACTIVE, now = now)
                    TrustAnchorEventStore.record(eventType = TrustAnchorEventType.KEY_ROTATED, subject = replacement, now = now)
                }
                recordFederationAudit(
                    actor = current,
                    entityType = AuditEntityType.TRUST_ANCHOR_SIGNING_KEY,
                    entityId = target[TrustAnchorSigningKeyTable.id],
                    action = AuditAction.VOID,
                    after =
                        buildJsonObject {
                            put("kid", kid)
                            put("wasActive", wasActive)
                            replacement?.let { put("replacementKid", it) }
                        },
                )
                requireOneActiveKey()
                with(TrustAnchorSigningKeyStore) { TrustAnchorSigningKeyStore.findByKid(kid = kid)!!.toDto() }
            }
        }

        override suspend fun listPoolMembers(): List<TrustAnchorPoolMemberDto> {
            requireAdmin()
            return transaction {
                with(TrustAnchorPoolStore) { TrustAnchorPoolStore.listAll().map { it.toDto() } }
            }
        }

        override suspend fun addPoolMember(homeServerUri: String): TrustAnchorPoolMemberDto {
            val current = requireAdmin()
            val target = checkedAddress(raw = homeServerUri)
            val now = nowLocalDateTime()
            return transaction {
                val stored = TrustAnchorPoolStore.listAll().map { it[TrustAnchorPoolMemberTable.homeServerUri] }
                requireRoomAndUnique(stored = stored, target = target, limit = poolLimit)
                val id =
                    try {
                        TrustAnchorPoolStore.insert(homeServerUri = target.value, now = now)
                    } catch (e: ExposedSQLException) {
                        // Concurrent double-add race -- see TrustAnchorPoolStore KDoc "Concurrency".
                        throw federationRefusal(FederationRefusalCode.DUPLICATE)
                    }
                TrustAnchorEventStore.record(eventType = TrustAnchorEventType.POOL_MEMBER_ADDED, subject = target.value, now = now)
                auditUri(
                    current = current,
                    entityType = AuditEntityType.TRUST_ANCHOR_POOL_MEMBER,
                    id = id,
                    action = AuditAction.CREATE,
                    uri = target.value,
                )
                with(TrustAnchorPoolStore) { TrustAnchorPoolStore.findByUri(target.value)!!.toDto() }
            }
        }

        override suspend fun removePoolMember(homeServerUri: String) {
            val current = requireAdmin()
            val stored =
                transaction {
                    findStored(
                        stored = TrustAnchorPoolStore.listAll().map { it[TrustAnchorPoolMemberTable.homeServerUri] },
                        given = homeServerUri,
                    )
                }
            requireStepUp(current = current, purpose = StepUpPurpose.FEDERATION_POOL_REMOVE, subject = stored)
            val now = nowLocalDateTime()
            transaction {
                val row = TrustAnchorPoolStore.findByUri(stored) ?: throw federationRefusal(FederationRefusalCode.NOT_FOUND)
                if (!TrustAnchorPoolStore.remove(stored)) throw federationRefusal(FederationRefusalCode.NOT_FOUND)
                TrustAnchorEventStore.record(eventType = TrustAnchorEventType.POOL_MEMBER_REMOVED, subject = stored, now = now)
                auditUri(
                    current = current,
                    entityType = AuditEntityType.TRUST_ANCHOR_POOL_MEMBER,
                    id = row[TrustAnchorPoolMemberTable.id],
                    action = AuditAction.VOID,
                    uri = stored,
                )
            }
        }

        override suspend fun listTrustedAnchors(): List<TrustedExternalAnchorDto> {
            requireAdmin()
            return transaction {
                with(TrustedAnchorStore) { TrustedAnchorStore.listAll().map { it.toDto() } }
            }
        }

        override suspend fun addTrustedAnchor(anchorEntityUri: String): TrustedExternalAnchorDto {
            val current = requireAdmin()
            val target = checkedAddress(raw = anchorEntityUri)
            val now = nowLocalDateTime()
            return transaction {
                val stored = TrustedAnchorStore.listAll().map { it[TrustedExternalAnchorTable.anchorEntityUri] }
                requireRoomAndUnique(stored = stored, target = target, limit = anchorLimit)
                val id =
                    try {
                        TrustedAnchorStore.insert(anchorEntityUri = target.value, now = now)
                    } catch (e: ExposedSQLException) {
                        // Concurrent double-add race -- see TrustedAnchorStore KDoc "Concurrency".
                        throw federationRefusal(FederationRefusalCode.DUPLICATE)
                    }
                TrustAnchorEventStore.record(eventType = TrustAnchorEventType.TRUSTED_ANCHOR_ADDED, subject = target.value, now = now)
                auditUri(
                    current = current,
                    entityType = AuditEntityType.TRUSTED_EXTERNAL_ANCHOR,
                    id = id,
                    action = AuditAction.CREATE,
                    uri = target.value,
                )
                with(TrustedAnchorStore) { TrustedAnchorStore.findByUri(target.value)!!.toDto() }
            }
        }

        override suspend fun removeTrustedAnchor(anchorEntityUri: String) {
            val current = requireAdmin()
            val stored =
                transaction {
                    findStored(
                        stored = TrustedAnchorStore.listAll().map { it[TrustedExternalAnchorTable.anchorEntityUri] },
                        given = anchorEntityUri,
                    )
                }
            requireStepUp(current = current, purpose = StepUpPurpose.FEDERATION_ANCHOR_REMOVE, subject = stored)
            val now = nowLocalDateTime()
            transaction {
                val row = TrustedAnchorStore.findByUri(stored) ?: throw federationRefusal(FederationRefusalCode.NOT_FOUND)
                if (!TrustedAnchorStore.remove(stored)) throw federationRefusal(FederationRefusalCode.NOT_FOUND)
                TrustAnchorEventStore.record(eventType = TrustAnchorEventType.TRUSTED_ANCHOR_REMOVED, subject = stored, now = now)
                auditUri(
                    current = current,
                    entityType = AuditEntityType.TRUSTED_EXTERNAL_ANCHOR,
                    id = row[TrustedExternalAnchorTable.id],
                    action = AuditAction.VOID,
                    uri = stored,
                )
            }
        }

        override suspend fun listEvents(): List<TrustAnchorEventDto> {
            requireAdmin()
            return transaction {
                with(TrustAnchorEventStore) { TrustAnchorEventStore.listRecent().map { it.toEventDto() } }
            }
        }

        override suspend fun resolveTrustChain(homeServerUri: String): TrustChainResolutionDto {
            val current = requireAdmin()
            val target = checkedAddress(raw = homeServerUri, resolveName = false)
            val home = target.value

            fun notTrusted(code: TrustChainReason) = TrustChainResolutionDto(homeServerUri = home, trusted = false, reasonCode = code)
            if (!chainLimiter.tryAcquire(
                    action = "trust-chain",
                    memberId = current.memberId,
                )
            ) {
                return notTrusted(TrustChainReason.RATE_LIMITED)
            }
            requireSafeAddress(home)
            val trustedAnchorUris =
                transaction {
                    TrustedAnchorStore.listAll().map { it[TrustedExternalAnchorTable.anchorEntityUri] }
                }
            if (trustedAnchorUris.isEmpty()) return notTrusted(TrustChainReason.NO_TRUSTED_ANCHORS)

            // Network only inside the time limit; no transaction is open here.
            return withTimeoutOrNull(chainTimeout) {
                var last = TrustChainReason.NOT_LISTED
                var trusted: TrustChainResolutionDto? = null
                for (anchorUri in trustedAnchorUris) {
                    when (val outcome = resolver.resolveOneHop(homeServerUri = home, anchorEntityUri = anchorUri)) {
                        is OneHopResolution.Trusted -> {
                            trusted =
                                TrustChainResolutionDto(homeServerUri = home, trusted = true, anchorEntityUri = outcome.anchorEntityUri)
                        }
                        is OneHopResolution.NotTrusted -> {
                            logger.info { "Trust chain not established via $anchorUri: ${outcome.reason}" }
                            last = outcome.code
                        }
                    }
                    if (trusted != null) break
                }
                trusted ?: notTrusted(last)
            } ?: notTrusted(TrustChainReason.TIMEOUT)
        }

        private fun requireRevocable(
            kid: String,
            forUpdate: Boolean,
        ): ResultRow {
            val target =
                TrustAnchorSigningKeyStore.findByKid(kid = kid, forUpdate = forUpdate)
                    ?: throw NotFoundException("Trust-Anchor signing key not found")
            if (target[TrustAnchorSigningKeyTable.status] == TrustAnchorSigningKeyStatus.REVOKED) {
                throw ConflictException("Trust-Anchor signing key is already revoked")
            }
            return target
        }

        /** Defense in depth: rolls the transaction back if a change would leave no or several `ACTIVE` keys. */
        private fun requireOneActiveKey() {
            val active =
                TrustAnchorSigningKeyStore.listAll().count {
                    it[TrustAnchorSigningKeyTable.status] == TrustAnchorSigningKeyStatus.ACTIVE
                }
            check(active == 1) { "Trust Anchor must have exactly one ACTIVE signing key, found $active" }
        }

        /** The address an administrator typed: normalised and (unless [resolveName] is `false`) a permitted public target. */
        private fun checkedAddress(
            raw: String,
            resolveName: Boolean = true,
        ): NormalizedFederationUri {
            val target =
                try {
                    FederationUri.normalize(raw = raw, allowPath = true)
                } catch (e: UnsafeFederationUrlException) {
                    throw federationRefusal(e.reason)
                }
            if (resolveName) requireSafeAddress(target.value)
            return target
        }

        private fun requireSafeAddress(url: String) {
            try {
                requireSafeFederationUrl(urlString = url, resolve = resolve)
            } catch (e: UnsafeFederationUrlException) {
                throw federationRefusal(e.reason)
            }
        }

        private fun requireRoomAndUnique(
            stored: List<String>,
            target: NormalizedFederationUri,
            limit: Int,
        ) {
            if (stored.any { it == target.value || FederationUri.normalizeOrNull(it)?.value == target.value }) {
                throw federationRefusal(FederationRefusalCode.DUPLICATE)
            }
            if (stored.size >= limit) throw federationRefusal(FederationRefusalCode.LIMIT_REACHED)
        }

        /** The stored spelling of [given]: exact first (rows of older versions stay removable), else by canonical spelling. */
        private fun findStored(
            stored: List<String>,
            given: String,
        ): String {
            if (given in stored) return given
            val canonical = FederationUri.normalizeOrNull(given)?.value
            return stored.firstOrNull { canonical != null && FederationUri.normalizeOrNull(it)?.value == canonical }
                ?: throw federationRefusal(FederationRefusalCode.NOT_FOUND)
        }

        private fun requireStepUp(
            current: CurrentMember,
            purpose: StepUpPurpose,
            subject: String?,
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

        private fun auditKey(
            current: CurrentMember,
            row: ResultRow,
            action: AuditAction,
            status: TrustAnchorSigningKeyStatus,
        ) = recordFederationAudit(
            actor = current,
            entityType = AuditEntityType.TRUST_ANCHOR_SIGNING_KEY,
            entityId = row[TrustAnchorSigningKeyTable.id],
            action = action,
            after =
                buildJsonObject {
                    put("kid", row[TrustAnchorSigningKeyTable.kid])
                    put("status", status.name)
                },
        )

        private fun auditUri(
            current: CurrentMember,
            entityType: AuditEntityType,
            id: Uuid,
            action: AuditAction,
            uri: String,
        ) {
            val after: JsonObject = buildJsonObject { put("uri", uri) }
            recordFederationAudit(actor = current, entityType = entityType, entityId = id, action = action, after = after)
        }

        private suspend fun requireAdmin(): CurrentMember {
            val current = resolveCurrentMember(call)
            current.requireRole(AccountRole.ADMIN)
            return current
        }

        private fun nowLocalDateTime(): LocalDateTime = DbClock.nowLocalDateTime()
    }
