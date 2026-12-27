package network.lapis.cloud.server.governance.proxy

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.governance.deadline.plusWall
import network.lapis.cloud.server.governance.session.SESSION_MEETING_AT
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.server.governance.session.SessionScene
import network.lapis.cloud.server.governance.session.scene
import network.lapis.cloud.server.governance.written.WrittenResolutionOperations
import network.lapis.cloud.server.governance.written.writtenResolutionPdf
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.GovernanceReads
import network.lapis.cloud.server.rpc.computeQuorum
import network.lapis.cloud.server.rpc.tallyElectionLocked
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AttendanceStatus
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.DirectMessageRules
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.PaperProxyInput
import network.lapis.cloud.shared.domain.ProxyAdmissionDecision
import network.lapis.cloud.shared.domain.ProxyAdmissionInput
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.ProxyCandidateRole
import network.lapis.cloud.shared.domain.ResolutionMode
import network.lapis.cloud.shared.domain.VotingProxyChannel
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import network.lapis.cloud.shared.domain.WrittenResolutionInput
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.DecisionDeadlinePassedException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.days
import kotlin.uuid.Uuid

/** V1.9.402 -- voting proxy and written resolution against a real database (H2 and PostgreSQL). */
abstract class DecisionPathsScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = SessionFixture()
        val policy = VotingRightPolicy.LEGACY
        val proxies = VotingProxyOperations(policy)
        val written = WrittenResolutionOperations(policy)
        beforeSpec { db.activate() }
        installLaneGuards(db = db, checkDeadlocks = true)
        afterSpec {
            fx.cleanup()
            db.deactivate()
        }

        fun sceneWith(
            max: Int = 1,
            admission: ProxyAdmissionMode = ProxyAdmissionMode.PER_MEETING,
        ): SessionScene {
            val s = fx.scene(peers = 5)
            enableDecisionPaths(admin = adminOf(fx), committee = s.committee, max = max, admission = admission)
            return s
        }

        fun statusOf(
            s: SessionScene,
            grantor: CurrentMember,
        ) = proxies.overview(current = s.lead, meetingId = s.meetingId).proxies.single { it.grantorMemberId == grantor.memberId.toString() }

        fun quorum(s: SessionScene) =
            transaction {
                computeQuorum(
                    policy = policy,
                    meetingId = s.meetingId,
                    committeeId = s.committee,
                    scheduledDate = SESSION_MEETING_AT.date,
                )
            }

        fun admit(
            s: SessionScene,
            max: Int? = null,
        ) {
            val resolution = recordQuorumResolution(s = s)
            proxies.decideAdmission(
                current = s.lead,
                meetingId = s.meetingId,
                input =
                    ProxyAdmissionInput(
                        meetingId = s.meetingId.toString(),
                        decision = ProxyAdmissionDecision.ADMITTED,
                        max = max,
                        resolutionId = resolution.id,
                    ),
            )
        }

        test("switched off: nothing can be declared and the quorum counts 'represented' as before") {
            val s = fx.scene()
            val (a, b) = s.peers
            shouldThrow<ForbiddenException> { proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId) }
            fx.putAttendance(meetingId = s.meetingId, member = a, status = AttendanceStatus.PRESENT)
            fx.putAttendance(meetingId = s.meetingId, member = b, status = AttendanceStatus.REPRESENTED, representedBy = a)
            val q = quorum(s)
            q.presentCount shouldBe 2
            q.proxyCount shouldBe 0
            q.representedExcluded shouldBe false
        }

        test("declaration rules: self, chain, maximum, non-voter, second declaration") {
            val s = sceneWith()
            val (a, b, c, d) = s.peers
            val stranger = fx.newMember(name = "DP Stranger")
            shouldThrow<ConflictException> { proxies.declare(current = a, meetingId = s.meetingId, holderId = a.memberId) }
            shouldThrow<ConflictException> { proxies.declare(current = a, meetingId = s.meetingId, holderId = stranger.memberId) }
            proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
            shouldThrow<ConflictException> { proxies.declare(current = a, meetingId = s.meetingId, holderId = c.memberId) }
            shouldThrow<ConflictException> { proxies.declare(current = b, meetingId = s.meetingId, holderId = c.memberId) }
            shouldThrow<ConflictException> { proxies.declare(current = c, meetingId = s.meetingId, holderId = a.memberId) }
            shouldThrow<ConflictException> { proxies.declare(current = d, meetingId = s.meetingId, holderId = b.memberId) }
            val own = statusOf(s, a)
            own.status shouldBe VotingProxyStatus.WAITING
            own.channel shouldBe VotingProxyChannel.PORTAL
            auditCount(type = AuditEntityType.VOTING_PROXY, entityId = Uuid.parse(own.id)) shouldBe 1L
        }

        test("paper: only chair or minute taker record it, not presented after the opening; strangers cannot revoke") {
            val s = sceneWith()
            val (a, b, c) = s.peers
            val past = LocalDateTime(2026, 1, 2, 10, 0)

            fun input(presented: LocalDateTime) =
                PaperProxyInput(
                    meetingId = s.meetingId.toString(),
                    grantorMemberId = a.memberId.toString(),
                    holderMemberId = b.memberId.toString(),
                    presentedAt = presented,
                )
            shouldThrow<ForbiddenException> { proxies.recordPaper(current = c, meetingId = s.meetingId, input = input(past)) }
            shouldThrow<ConflictException> {
                proxies.recordPaper(current = s.minutes, meetingId = s.meetingId, input = input(LocalDateTime(2099, 1, 1, 0, 0)))
            }
            proxies.recordPaper(current = s.minutes, meetingId = s.meetingId, input = input(past))
            val id = Uuid.parse(statusOf(s, a).id)
            statusOf(s, a).channel shouldBe VotingProxyChannel.PAPER
            shouldThrow<NotFoundException> { proxies.revoke(current = c, proxyId = id) }
            shouldThrow<NotFoundException> { proxies.revoke(current = b, proxyId = id) }
            proxies.revoke(current = a, proxyId = id)
            statusOf(s, a).statusReason shouldBe VotingProxyStatusReason.REVOKED_BY_GRANTOR
        }

        test("'represented' and a proxy exclude each other in both directions") {
            val s = sceneWith()
            val (a, b) = s.peers
            fx.putAttendance(meetingId = s.meetingId, member = a, status = AttendanceStatus.REPRESENTED, representedBy = b)
            shouldThrow<ConflictException> { proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId) }
            val s2 = sceneWith()
            val (c, d) = s2.peers
            proxies.declare(current = c, meetingId = s2.meetingId, holderId = d.memberId)
            shouldThrow<ConflictException> {
                transaction {
                    network.lapis.cloud.server.governance.session.AttendanceWriter.upsert(
                        meetingId = s2.meetingId,
                        memberId = c.memberId,
                        status = AttendanceStatus.REPRESENTED,
                        representedBy = d.memberId,
                        note = null,
                        now = LocalDateTime(2026, 1, 1, 0, 0),
                    )
                }
            }
        }

        test("admission needs an adopted resolution of this meeting; then the proxy counts for the quorum") {
            val s = sceneWith()
            val other = sceneWith()
            val (a, b) = s.peers
            proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
            val foreign = recordQuorumResolution(s = other)
            shouldThrow<ConflictException> {
                proxies.decideAdmission(
                    current = s.lead,
                    meetingId = s.meetingId,
                    input =
                        ProxyAdmissionInput(
                            meetingId = s.meetingId.toString(),
                            decision = ProxyAdmissionDecision.ADMITTED,
                            resolutionId = foreign.id,
                        ),
                )
            }
            shouldThrow<ForbiddenException> {
                proxies.decideAdmission(
                    current = a,
                    meetingId = s.meetingId,
                    input =
                        ProxyAdmissionInput(
                            meetingId = s.meetingId.toString(),
                            decision = ProxyAdmissionDecision.NOT_ADMITTED,
                            withoutResolution = true,
                        ),
                )
            }
            admit(s)
            statusOf(s, a).status shouldBe VotingProxyStatus.ACTIVE
            quorum(s).presentCount shouldBe 0
            fx.putAttendance(meetingId = s.meetingId, member = b, status = AttendanceStatus.PRESENT)
            val q = quorum(s)
            q.presentCount shouldBe 2
            q.personsPresent shouldBe 1
            q.proxyCount shouldBe 1
            // a headcount resolution cannot hold more votes than voting rights present
            shouldThrow<ConflictException> { recordQuorumResolution(s = s, yes = 3) }
            recordQuorumResolution(s = s, yes = 2).proxyVoteCount shouldBe 1
            // the grantor shows up: counted once, as a person
            fx.putAttendance(meetingId = s.meetingId, member = a, status = AttendanceStatus.PRESENT)
            quorum(s).proxyCount shouldBe 0
            quorum(s).presentCount shouldBe 2
            shouldThrow<ConflictException> { admit(s) }
        }

        test("switching the function off is refused while proxies are open") {
            val s = sceneWith()
            val (a, b) = s.peers
            proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
            shouldThrow<ConflictException> { enableDecisionPaths(admin = adminOf(fx), committee = s.committee, proxy = false) }
        }

        test("open election: the holder casts the carried ballot, the grantor is blocked, and the tally counts it") {
            val s = sceneWith()
            val grantor = s.peers[3]
            val holder = s.peers[4]
            proxies.declare(current = grantor, meetingId = s.meetingId, holderId = holder.memberId)
            admit(s)
            fx.putAttendance(meetingId = s.meetingId, member = holder, status = AttendanceStatus.PRESENT)
            val election = openYesNoElection(s = s)
            castYes(voter = grantor, election = election).exceptionOrNull().shouldBeInstanceOf<ConflictException>()
            castYes(
                voter = s.participant,
                election = election,
                onBehalfOf = grantor,
            ).exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
            castYes(voter = holder, election = election, onBehalfOf = grantor).isSuccess shouldBe true
            castYes(voter = holder, election = election).isSuccess shouldBe true
            ballotsOf(election) shouldBe setOf(grantor.memberId to holder.memberId, holder.memberId to null)
            castYes(voter = holder, election = election, onBehalfOf = grantor).exceptionOrNull()!!.message!! shouldContain
                "schon abgestimmt"
            val board = s.peers.take(3)
            val tallied =
                transaction {
                    ElectionTable.update({ ElectionTable.id eq election }) {
                        it[status] = network.lapis.cloud.shared.domain.ElectionStatus.CLOSED
                        it[votingClosedAt] = LocalDateTime(2030, 5, 4, 20, 0)
                    }
                    board.take(2).forEach { approver ->
                        network.lapis.cloud.server.db.generated.ElectionTallyApprovalTable.insert {
                            it[id] = Uuid.random()
                            it[electionId] = election
                            it[memberId] = approver.memberId
                            it[approvedAt] = LocalDateTime(2030, 5, 4, 20, 0)
                        }
                    }
                    val motionRow =
                        network.lapis.cloud.server.rpc.MotionDecisionLock.lockMotion(
                            network.lapis.cloud.server.rpc
                                .lockElectionRow(election)[ElectionTable.motionId],
                        )
                    tallyElectionLocked(
                        policy = policy,
                        electionMotionRow = motionRow,
                        electionRow =
                            network.lapis.cloud.server.rpc
                                .lockElectionRow(election),
                        actor = board.first(),
                    )
                    GovernanceReads.listResolutions(meetingId = s.meetingId).single { it.resolutionMode == ResolutionMode.DEMOCRATIC }
                }
            tallied.votesYes shouldBe 2
            tallied.proxyVoteCount shouldBe 1
        }

        test("the grantor may vote while the holder is absent; present grantors vote themselves") {
            val s = sceneWith()
            val grantor = s.peers[3]
            val holder = s.peers[4]
            proxies.declare(current = grantor, meetingId = s.meetingId, holderId = holder.memberId)
            admit(s)
            val election = openYesNoElection(s = s)
            castYes(voter = holder, election = election, onBehalfOf = grantor).exceptionOrNull().shouldBeInstanceOf<ConflictException>()
            castYes(voter = grantor, election = election).isSuccess shouldBe true
            fx.putAttendance(meetingId = s.meetingId, member = holder, status = AttendanceStatus.PRESENT)
            castYes(voter = holder, election = election, onBehalfOf = grantor).isSuccess shouldBe false
            ballotsOf(election) shouldBe setOf(grantor.memberId to null)
        }

        test("secret election: a carried ballot is refused and writes nothing; the grantor votes themselves") {
            val s = sceneWith()
            val grantor = s.peers[3]
            val holder = s.peers[4]
            proxies.declare(current = grantor, meetingId = s.meetingId, holderId = holder.memberId)
            admit(s)
            fx.putAttendance(meetingId = s.meetingId, member = holder, status = AttendanceStatus.PRESENT)
            val election = openYesNoElection(s = s, secret = true)
            castYes(voter = holder, election = election, onBehalfOf = grantor).exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
            ballotsOf(election) shouldBe emptySet()
            castYes(voter = grantor, election = election).isSuccess shouldBe true
            ballotsOf(election) shouldBe setOf(null to null)
        }

        test("without a decision the first opened ballot refuses every waiting proxy") {
            val s = sceneWith()
            val (a, b) = s.peers
            proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
            openYesNoElection(s = s)
            statusOf(s, a).status shouldBe VotingProxyStatus.NOT_ADMITTED
            statusOf(s, a).statusReason shouldBe VotingProxyStatusReason.NO_DECISION_BEFORE_FIRST_VOTE
            shouldThrow<ConflictException> {
                proxies.declare(
                    current = s.peers[3],
                    meetingId = s.meetingId,
                    holderId = s.peers[4].memberId,
                )
            }
        }

        test("all-meetings admission applies at the opening and ends with the meeting") {
            val s = sceneWith(admission = ProxyAdmissionMode.ALL_MEETINGS)
            val (a, b) = s.peers
            proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
            transaction { VotingProxyLifecycle.onMeetingOpened(s.meetingId).record(s.lead) }
            statusOf(s, a).status shouldBe VotingProxyStatus.ACTIVE
            transaction { VotingProxyLifecycle.onMeetingClosedOrCancelled(meetingId = s.meetingId, cancelled = false).record(s.lead) }
            statusOf(s, a).status shouldBe VotingProxyStatus.ENDED
            statusOf(s, a).statusReason shouldBe VotingProxyStatusReason.MEETING_CLOSED
        }

        test("a held meeting keeps its quorum; a meeting set back to planned does not count ended proxies") {
            val s = sceneWith()
            val (a, b, c, d) = s.peers
            proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
            admit(s)
            listOf(b, c, d).forEach { fx.putAttendance(meetingId = s.meetingId, member = it, status = AttendanceStatus.PRESENT) }
            quorum(s).presentCount shouldBe 4

            fun setStatus(status: MeetingStatus) =
                transaction { MeetingTable.update({ MeetingTable.id eq s.meetingId }) { it[MeetingTable.status] = status } }
            setStatus(MeetingStatus.HELD)
            transaction { VotingProxyLifecycle.onMeetingClosedOrCancelled(meetingId = s.meetingId, cancelled = false).record(s.lead) }
            statusOf(s, a).status shouldBe VotingProxyStatus.ENDED
            val held = quorum(s)
            held.presentCount shouldBe 4
            held.proxyCount shouldBe 1
            recordQuorumResolution(s = s, yes = 4).proxyVoteCount shouldBe 1
            setStatus(MeetingStatus.PLANNED)
            quorum(s).presentCount shouldBe 3
        }

        test("all-meetings admission: no decision per meeting; a paper proxy after the opening applies at once") {
            val s = sceneWith(admission = ProxyAdmissionMode.ALL_MEETINGS)
            val (a, b) = s.peers
            proxies.overview(current = s.lead, meetingId = s.meetingId).canDecideAdmission shouldBe false
            shouldThrow<ConflictException> {
                proxies.decideAdmission(
                    current = s.lead,
                    meetingId = s.meetingId,
                    input =
                        ProxyAdmissionInput(
                            meetingId = s.meetingId.toString(),
                            decision = ProxyAdmissionDecision.NOT_ADMITTED,
                            withoutResolution = true,
                        ),
                )
            }
            transaction {
                MeetingTable.update({ MeetingTable.id eq s.meetingId }) { it[openedAt] = LocalDateTime(2026, 6, 1, 10, 0) }
            }
            proxies.recordPaper(
                current = s.minutes,
                meetingId = s.meetingId,
                input =
                    PaperProxyInput(
                        meetingId = s.meetingId.toString(),
                        grantorMemberId = a.memberId.toString(),
                        holderMemberId = b.memberId.toString(),
                        presentedAt = LocalDateTime(2026, 1, 2, 10, 0),
                    ),
            )
            statusOf(s, a).status shouldBe VotingProxyStatus.ACTIVE
        }

        fun start(
            s: SessionScene,
            rule: WrittenResolutionRule = WrittenResolutionRule.UNANIMOUS_CONSENT,
            closesAt: LocalDateTime = OrganizationTimeZone.wallNow().plusWall(7.days),
        ) = written.start(
            current = s.lead,
            committeeId = s.committee,
            input =
                WrittenResolutionInput(
                    committeeId = s.committee.toString(),
                    title = "Umlauf",
                    text = "Text",
                    rule = rule,
                    majority = null,
                    closesAt = closesAt,
                ),
        )

        test("written: start rights, minimum deadline, switched-off committee") {
            val s = sceneWith()
            shouldThrow<ForbiddenException> {
                written.start(
                    current = s.participant,
                    committeeId = s.committee,
                    input =
                        WrittenResolutionInput(
                            committeeId = s.committee.toString(),
                            title = "x",
                            text = "y",
                            rule = WrittenResolutionRule.UNANIMOUS_CONSENT,
                            closesAt = OrganizationTimeZone.wallNow().plusWall(7.days),
                        ),
                )
            }
            shouldThrow<ConflictException> { start(s, closesAt = OrganizationTimeZone.wallNow().plusWall(1.days.div(2))) }
            shouldThrow<ForbiddenException> { start(fx.scene()) }
        }

        test("written: unanimous consent adopts once, numbers in the committee's series, no figures before") {
            val s = sceneWith()
            val before = recordQuorumResolution(s = s)
            val dto = start(s)
            val id = Uuid.parse(dto.id)
            dto.votesYes.shouldBeNull()
            dto.electorateCount shouldBe s.everyone.size
            val voters = s.everyone
            voters.dropLast(1).forEach { written.cast(current = it, id = id, answer = ElectionAnswer.YES) }
            val member = written.get(current = s.minutes, id = id)
            member.participationCount.shouldBeNull()
            member.votesYes.shouldBeNull()
            written.get(current = s.lead, id = id).participationCount shouldBe voters.size - 1
            writtenResolutionPdf(current = s.lead, rawId = id.toString(), policy = policy).shouldBeNull()
            shouldThrow<ConflictException> { written.cast(current = voters.first(), id = id, answer = ElectionAnswer.NO) }
            val done = written.cast(current = voters.last(), id = id, answer = ElectionAnswer.YES)
            done.status shouldBe WrittenResolutionStatus.ADOPTED
            done.votesYes shouldBe voters.size
            done.resolutionNumber.shouldNotBeNull()
            done.resolutionNumber!!.substringAfterLast("-").toInt() shouldBe before.number.substringAfterLast("-").toInt() + 1
            val book = transaction { GovernanceReads.listResolutions(committeeId = s.committee) }
            book shouldHaveSize 2
            val entry = book.single { it.resolutionMode == ResolutionMode.WRITTEN_RESOLUTION }
            entry.meetingId.shouldBeNull()
            entry.writtenResolutionId shouldBe dto.id
            transaction { GovernanceReads.listResolutions(committeeId = s.committee, meetingResolutionsOnly = true) } shouldHaveSize 1
            writtenResolutionPdf(current = s.lead, rawId = id.toString(), policy = policy).shouldNotBeNull()
            writtenResolutionPdf(current = fx.newMember(name = "DP Outsider"), rawId = id.toString(), policy = policy).shouldNotBeNull()
        }

        test("written: the first No ends it, without an entry in the resolution book and hidden from outsiders") {
            val s = sceneWith()
            val id = Uuid.parse(start(s).id)
            val outsider = fx.newMember(name = "DP Outsider 2")
            shouldThrow<NotFoundException> { written.get(current = outsider, id = id) }
            shouldThrow<NotFoundException> { written.cast(current = outsider, id = id, answer = ElectionAnswer.YES) }
            val done = written.cast(current = s.participant, id = id, answer = ElectionAnswer.NO)
            done.status shouldBe WrittenResolutionStatus.NOT_REACHED
            done.notReachedReason shouldBe WrittenResolutionNotReachedReason.REFUSED
            done.resolutionNumber.shouldBeNull()
            transaction { GovernanceReads.listResolutions(committeeId = s.committee) } shouldHaveSize 0
            shouldThrow<NotFoundException> { written.get(current = outsider, id = id) }
            writtenResolutionPdf(current = outsider, rawId = id.toString(), policy = policy).shouldBeNull()
        }

        test("written: a member of the circle losing eligibility ends it (R14), on the tick as well as on a ballot") {
            val s = sceneWith()
            val id = Uuid.parse(start(s).id)
            transaction { MemberTable.update({ MemberTable.id eq s.participant.memberId }) { it[status] = MemberStatus.WITHDRAWN } }
            written.settle(id)
            written.get(current = s.lead, id = id).notReachedReason shouldBe WrittenResolutionNotReachedReason.ELECTORATE_CHANGED
        }

        test("written: the deadline with missing answers ends it on the tick") {
            val s = sceneWith()
            val id = Uuid.parse(start(s).id)
            transaction {
                network.lapis.cloud.server.db.generated.WrittenResolutionTable
                    .update({ network.lapis.cloud.server.db.generated.WrittenResolutionTable.id eq id }) {
                        it[closesAt] = LocalDateTime(2026, 1, 1, 0, 0)
                    }
            }
            shouldThrow<DecisionDeadlinePassedException> { written.cast(current = s.participant, id = id, answer = ElectionAnswer.YES) }
            written.settle(id)
            val done = written.get(current = s.lead, id = id)
            done.notReachedReason shouldBe WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES
            done.votesMissing shouldBe s.everyone.size
        }

        test("person search: no list, minimum length, cap, opt-out, and no hint who has transferred") {
            val s = fx.scene(peers = 12)
            enableDecisionPaths(admin = adminOf(fx), committee = s.committee)
            val (a, b, c) = s.peers

            fun search(
                who: CurrentMember,
                term: String,
                role: ProxyCandidateRole = ProxyCandidateRole.HOLDER,
            ) = proxies
                .searchCandidates(current = who, meetingId = s.meetingId, role = role, rawQuery = term)
                .items
                .map { Uuid.parse(it.id) }

            search(who = s.participant, term = "").shouldBeEmpty()
            search(who = s.participant, term = "MS").shouldBeEmpty()
            search(who = s.participant, term = "%%%").shouldBeEmpty()
            search(who = s.participant, term = "msx peer") shouldHaveSize DirectMessageRules.MAX_RECIPIENT_SEARCH_RESULTS
            search(who = s.participant, term = "MSX Participant").shouldBeEmpty()
            shouldThrow<ForbiddenException> { search(who = s.participant, term = "MSX", role = ProxyCandidateRole.GRANTOR) }
            shouldThrow<NotFoundException> { search(who = fx.newMember(name = "DP Outsider 3"), term = "MSX") }

            proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
            search(who = s.participant, term = "Peer 01") shouldBe listOf(a.memberId)
            search(who = s.minutes, term = "Peer 01").shouldBeEmpty()
            search(who = s.minutes, term = "Peer 02", role = ProxyCandidateRole.GRANTOR).shouldBeEmpty()

            transaction { MemberTable.update({ MemberTable.id eq c.memberId }) { it[dmDiscoverable] = false } }
            search(who = s.participant, term = "Peer 03").shouldBeEmpty()
            search(who = s.minutes, term = "Peer 03") shouldBe listOf(c.memberId)
        }

        test("written: the list is filtered like the single read") {
            val s = sceneWith()
            val open = start(s).id
            val decided = Uuid.parse(start(s).id)
            s.everyone.forEach { written.cast(current = it, id = decided, answer = ElectionAnswer.YES) }
            val refused = start(s).id
            written.cast(current = s.participant, id = Uuid.parse(refused), answer = ElectionAnswer.NO)
            val outsider = fx.newMember(name = "DP Outsider 4")

            fun listed(who: CurrentMember) = written.list(current = who, committeeId = s.committee).map { it.id }.toSet()
            listed(outsider) shouldBe setOf(decided.toString())
            written
                .list(current = outsider, committeeId = null)
                .map { it.id }
                .filter { it == open || it == refused }
                .shouldBeEmpty()
            listed(s.participant) shouldBe setOf(open, decided.toString(), refused)
            listed(adminOf(fx)) shouldBe setOf(open, decided.toString(), refused)
        }
    })
