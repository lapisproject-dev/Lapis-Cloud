package network.lapis.cloud.server.routes

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.mail.PasswordResetMailer
import network.lapis.cloud.server.security.PasswordHasher
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DeliveryStatus
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** Rows and helpers shared by the V1.9.389 login-protection scenarios (H2 and PostgreSQL lanes). */
internal class LoginProtectionFixtures {
    private val created = mutableListOf<Uuid>()

    object NoopMailer : PasswordResetMailer {
        override fun send(
            email: String,
            rawToken: String,
        ): DeliveryStatus = DeliveryStatus.SENT
    }

    fun member(
        email: String,
        password: String,
        displayName: String = "Protection Test",
    ): Uuid {
        val id = Uuid.random()
        transaction {
            MemberTable.insert {
                it[MemberTable.id] = id
                it[MemberTable.displayName] = displayName
                it[MemberTable.email] = email
                it[status] = MemberStatus.ACTIVE
                it[joinedAt] = LocalDate(2026, 1, 1)
                it[membershipTierId] = null
            }
            AccountTable.insert {
                it[AccountTable.id] = Uuid.random()
                it[memberId] = id
                it.legacyAccountRole(role = AccountRole.MEMBER)
                it[passwordHash] = PasswordHasher.hash(password)
            }
        }
        created += id
        return id
    }

    fun displayName(id: Uuid): String =
        transaction { MemberTable.selectAll().where { MemberTable.id eq id }.single()[MemberTable.displayName] }

    fun rename(
        id: Uuid,
        name: String,
    ) {
        transaction { MemberTable.update({ MemberTable.id eq id }) { it[displayName] = name } }
    }

    fun sessionCount(id: Uuid): Long = transaction { SessionTable.selectAll().where { SessionTable.memberId eq id }.count() }

    fun cleanUp() {
        if (created.isEmpty()) return
        transaction {
            SessionTable.deleteWhere { SessionTable.memberId inList created }
            AccountTable.deleteWhere { AccountTable.memberId inList created }
            MemberTable.deleteWhere { MemberTable.id inList created }
        }
        created.clear()
    }
}
