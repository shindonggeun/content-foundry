package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.ProductionStep
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.IdempotencyConflictException
import foundry.support.PostgresApiTest
import foundry.support.addChannel
import foundry.support.addUser
import foundry.support.concurrently
import foundry.support.count
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

@PostgresApiTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProductionPauseStorePostgresTest @Autowired constructor(
    private val admin: ProductionPauseAdmin,
    private val jdbc: JdbcClient,
    passwords: PasswordHasher,
) {
    private val actor = jdbc.addUser(passwords, admin = true).let { Actor(it.id, it.loginId, true) }

    private fun change(
        scope: ProductionPause,
        paused: Boolean,
        key: UUID = UUID.randomUUID(),
        reason: PauseReason = if (paused) PauseReason.INCIDENT else PauseReason.RESOLVED,
    ) = admin.change(actor, scope, paused, reason, key.toString(), key.toString())

    private fun history(channel: ProductionPause.Channel) = jdbc.sql(
        """
        SELECT a.action, a.safe_details->>'reason' AS reason, a.safe_details->>'revision' AS revision
        FROM audit_log a JOIN production_pause_state s ON s.id = a.entity_id
        WHERE s.channel_id = ? AND a.channel_id = s.channel_id AND a.actor_id = ?
          AND a.entity_type = 'PRODUCTION_PAUSE' AND a.safe_details->>'scope' = 'CHANNEL'
        ORDER BY (a.safe_details->>'revision')::bigint
        """,
    ).params(channel.id, actor.userId).query { rs, _ ->
        listOf(rs.getString("revision"), rs.getString("action"), rs.getString("reason"))
    }.list()

    @Test
    fun `only administrators can read or change state even with a replay key`() {
        val channel = ProductionPause.Channel(jdbc.addChannel())
        val key = UUID.randomUUID()
        val denied = actor.copy(admin = false)
        assertTrue(change(channel, true, key))
        assertThrows<ActionNotAllowedException> { admin.policy(denied) }
        for (paused in listOf(true, false)) {
            assertThrows<ActionNotAllowedException> {
                admin.change(denied, channel, paused, PauseReason.INCIDENT, key.toString(), "denied")
            }
        }
        assertEquals(1, history(channel).size)
    }

    @Test
    fun `persisted scopes survive partial resume and never block follow up`() {
        val a = ProductionPause.Channel(jdbc.addChannel())
        val b = jdbc.addChannel()
        val x = ProductionPause.Provider("FAKE_X")
        val y = ProductionPause.Provider("FAKE_Y")
        val scopes = listOf(ProductionPause.Global, a, x, ProductionPause.Publication)
        try {
            scopes.forEach { assertTrue(change(it, true)) }
            val snapshot = admin.policy(actor)
            assertEquals(scopes, snapshot.blockers(a.id, ProductionStep.Publish(x)))
            assertTrue(snapshot.blockers(a.id, ProductionStep.FollowUp).isEmpty())
            assertTrue(change(ProductionPause.Global, false))
            val partial = admin.policy(actor)
            assertEquals(listOf(a, x), partial.blockers(a.id, ProductionStep.Submit(x)))
            assertEquals(listOf(x), partial.blockers(b, ProductionStep.Submit(x)))
            assertEquals(listOf(ProductionPause.Publication), partial.blockers(b, ProductionStep.Publish(y)))
            assertTrue(partial.blockers(b, ProductionStep.Start(y)).isEmpty())
            assertTrue(change(a, false))
            assertEquals(listOf(x), admin.policy(actor).blockers(a.id, ProductionStep.Submit(x)))
            assertEquals(1, jdbc.count(
                "audit_log WHERE actor_id = ? AND channel_id IS NULL AND action = 'PRODUCTION_PAUSED' " +
                    "AND safe_details->>'provider' = 'FAKE_X' AND safe_details->>'scope' = 'PROVIDER'", actor.userId,
            ))
        } finally {
            scopes.forEach { change(it, false) }
        }
    }

    @Test
    fun `noop and delayed retries never reverse a later transition`() {
        val channel = ProductionPause.Channel(jdbc.addChannel())
        val first = UUID.randomUUID()
        val noop = UUID.randomUUID()
        assertFalse(change(channel, false))
        assertTrue(change(channel, true, first))
        assertFalse(change(channel, true, noop))
        assertTrue(change(channel, false))
        assertTrue(change(channel, true, first))
        assertFalse(change(channel, true, noop))
        assertThrows<IdempotencyConflictException> { change(channel, false, first) }
        assertThrows<IdempotencyConflictException> { change(channel, true, first, PauseReason.MAINTENANCE) }
        assertTrue(admin.policy(actor).blockers(channel.id, ProductionStep.Start()).isEmpty())
        assertEquals(
            listOf(listOf("1", "PRODUCTION_PAUSED", "INCIDENT"), listOf("2", "PRODUCTION_RESUMED", "RESOLVED")),
            history(channel),
        )
    }

    @Test
    fun `audit failure rolls back state revision and request claim in both directions`() {
        val channel = ProductionPause.Channel(jdbc.addChannel())
        for (paused in listOf(true, false)) {
            val key = UUID.randomUUID()
            val before = history(channel)
            jdbc.whileFailing("INSERT", "audit_log", "NEW.channel_id = '${channel.id}'") {
                assertThrows<DataAccessException> { change(channel, paused, key) }
            }
            assertEquals(before, history(channel))
            assertEquals(0, jdbc.count("idempotent_requests WHERE idempotency_key = ?", key.toString()))
            assertEquals(!paused, channel in admin.policy(actor).blockers(channel.id, ProductionStep.Start()))
            assertTrue(change(channel, paused, key))
        }
        assertEquals(listOf("1", "2"), history(channel).map { it.first() })
    }

    @Test
    fun `concurrent duplicate keys and independent commands record each transition once`() {
        val channel = ProductionPause.Channel(jdbc.addChannel())
        val key = UUID.randomUUID()
        assertEquals(List(6) { true }, concurrently(6) { change(channel, true, key) })
        assertEquals(1, concurrently(6) { change(channel, false) }.count { it })
        assertEquals(2, history(channel).size)
    }

    @Test
    fun `opposing concurrent commands serialize in audit revision order`() {
        val channel = ProductionPause.Channel(jdbc.addChannel())
        val changed = concurrently(8) { change(channel, it % 2 == 0) }.count { it }
        val events = history(channel)
        assertEquals(changed, events.size)
        assertTrue(events.isNotEmpty())
        events.forEachIndexed { index, row ->
            assertEquals((index + 1).toString(), row.first())
            assertEquals(if (index % 2 == 0) "PRODUCTION_PAUSED" else "PRODUCTION_RESUMED", row[1])
        }
        val active = channel in admin.policy(actor).blockers(channel.id, ProductionStep.Start())
        assertEquals(changed % 2 == 1, active)
    }
}
