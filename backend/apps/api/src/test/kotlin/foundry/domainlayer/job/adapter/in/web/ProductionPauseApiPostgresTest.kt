package foundry.domainlayer.job.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addChannel
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.count
import foundry.support.randomKey
import foundry.support.request
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@PostgresApiTest
class ProductionPauseApiPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private val admin = jdbc.addUser(passwords, admin = true)
    private val session = admin.openSession(port)

    @Test
    fun `authentication csrf and administrator checks run before parsing the change`() {
        val body = """{"scope":"GLOBAL","paused":true,"reason":"INCIDENT"}"""
        val member = jdbc.addUser(passwords).openSession(port)
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", PATH))
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "POST", PATH, body = body))
        assertError(403, "CSRF_TOKEN_INVALID", request(port, "POST", PATH, "Cookie", session.cookie, body = body))
        assertError(403, "CHANNEL_ACCESS_DENIED", request(port, "GET", PATH, *member.headers))
        assertError(403, "CHANNEL_ACCESS_DENIED", request(port, "POST", PATH, *member.headers, body = "{"))
        assertEquals(0, auditCount(admin))
    }

    @Test
    fun `a role revoked after the request is authenticated does not authorize the change`() {
        val channel = jdbc.addChannel()
        val key = randomKey()
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.prepareStatement("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE").use {
                it.setObject(1, admin.id)
                it.execute()
            }
            val response = CompletableFuture.supplyAsync { change("CHANNEL", channelId = channel, key = key) }
            await().atMost(Duration.ofSeconds(9)).until { holder.blocksAnother() }
            holder.prepareStatement("UPDATE users SET is_admin = FALSE WHERE id = ?").use {
                it.setObject(1, admin.id)
                it.executeUpdate()
            }
            holder.commit()
            assertError(403, "CHANNEL_ACCESS_DENIED", response.get(10, TimeUnit.SECONDS))
        }
        assertEquals(0, keyCount(key))
        assertEquals(0, auditCount(admin))
        assertEquals(0, jdbc.count("production_pause_state WHERE channel_id = ?", channel))
    }

    @Test
    fun `strict input errors and a missing channel leave no claim state or audit`() {
        val missing = UUID.randomUUID()
        val key = randomKey()
        val cases = listOf(
            "{" to listOf(""),
            "[]" to listOf(""),
            """{"scope":"GLOBAL","scope":"PUBLICATION","paused":true,"reason":"INCIDENT"}""" to listOf(""),
            """{"scope":"GLOBAL","paused":true,"reason":"INCIDENT"} {}""" to listOf(""),
            """{"scope":"global","paused":"true","reason":"raw-reason-canary"}""" to listOf("/scope", "/paused", "/reason"),
            """{"scope":"GLOBAL","paused":true,"reason":null,"extra":"raw-reason-canary"}""" to listOf("/reason", "/extra"),
            """{"scope":"GLOBAL","paused":true,"reason":"INCIDENT","channelId":"$missing","provider":"FAKE"}""" to listOf("/channelId", "/provider"),
            """{"scope":"PUBLICATION","paused":true,"reason":"INCIDENT","provider":null}""" to listOf("/provider"),
            """{"scope":"CHANNEL","paused":true,"reason":"INCIDENT"}""" to listOf("/channelId"),
            """{"scope":"CHANNEL","paused":true,"reason":"INCIDENT","channelId":null}""" to listOf("/channelId"),
            """{"scope":"CHANNEL","paused":true,"reason":"INCIDENT","channelId":"1-1-1-1-1"}""" to listOf("/channelId"),
            """{"scope":"PROVIDER","paused":true,"reason":"INCIDENT"}""" to listOf("/provider"),
            """{"scope":"PROVIDER","paused":true,"reason":"INCIDENT","provider":"fake"}""" to listOf("/provider"),
        )
        val stateBefore = jdbc.count("production_pause_state")
        for ((body, paths) in cases) {
            val response = post(body, "Idempotency-Key", key)
            assertError(400, "VALIDATION_FAILED", response, *paths.toTypedArray())
            assertFalse("raw-reason-canary" in response.body())
        }
        val valid = command("CHANNEL", channelId = missing)
        for (keys in listOf(
            emptyArray(),
            arrayOf("Idempotency-Key", "short"),
            arrayOf("Idempotency-Key", "has space"),
            arrayOf("Idempotency-Key", "x".repeat(129)),
            arrayOf("Idempotency-Key", key, "Idempotency-Key", randomKey()),
        )) {
            assertError(400, "VALIDATION_FAILED", post(valid, *keys), "Idempotency-Key")
        }
        assertError(404, "RESOURCE_NOT_FOUND", change("CHANNEL", channelId = missing, key = key))
        assertEquals(stateBefore, jdbc.count("production_pause_state"))
        assertEquals(0, keyCount(key))
        assertEquals(0, auditCount(admin))
    }

    @Test
    fun `global channel provider and publication scopes are ordered and independent`() {
        val channelA = jdbc.addChannel()
        val channelB = jdbc.addChannel()
        val providerA = "TEST_A_" + UUID.randomUUID().toString().take(8).uppercase()
        val providerB = "TEST_B_" + UUID.randomUUID().toString().take(8).uppercase()
        val scopes = listOf(
            ScopeCall("PUBLICATION"), ScopeCall("PROVIDER", provider = providerB), ScopeCall("CHANNEL", channelA),
            ScopeCall("GLOBAL"), ScopeCall("PROVIDER", provider = providerA), ScopeCall("CHANNEL", channelB),
        )
        try {
            scopes.forEach { assertChanged(true, change(it.scope, channelId = it.channelId, provider = it.provider)) }
            val expected = listOf(
                mapOf("scope" to "GLOBAL"),
                *listOf(channelA, channelB).map(UUID::toString).sorted().map { mapOf("scope" to "CHANNEL", "channelId" to it) }.toTypedArray(),
                mapOf("scope" to "PROVIDER", "provider" to providerA),
                mapOf("scope" to "PROVIDER", "provider" to providerB),
                mapOf("scope" to "PUBLICATION"),
            ).map { Contracts.json.valueToTree<JsonNode>(it) }
            assertEquals(expected, active().filter { it in expected })
            assertChanged(true, change("PUBLICATION", paused = false))
            assertEquals(expected.dropLast(1), active().filter { it in expected })
        } finally {
            scopes.forEach { change(it.scope, paused = false, channelId = it.channelId, provider = it.provider) }
        }
    }

    @Test
    fun `late replay preserves its original outcome and idempotency is scoped by administrator and channel`() {
        val otherAdmin = jdbc.addUser(passwords, admin = true)
        val otherSession = otherAdmin.openSession(port)
        val firstChannel = jdbc.addChannel()
        val secondChannel = jdbc.addChannel()
        val firstKey = randomKey()
        val noopKey = randomKey()
        val spoofedTrace = "untrusted-trace"
        assertChanged(true, post(command("CHANNEL", channelId = firstChannel), "Idempotency-Key", firstKey, "X-Trace-Id", spoofedTrace))
        assertChanged(false, change("CHANNEL", channelId = firstChannel, key = noopKey))
        assertChanged(true, change("CHANNEL", channelId = secondChannel, key = firstKey))
        assertChanged(true, change("CHANNEL", paused = false, channelId = firstChannel, key = firstKey, asSession = otherSession))

        assertChanged(true, change("CHANNEL", channelId = firstChannel, key = firstKey))
        assertChanged(false, change("CHANNEL", channelId = firstChannel, key = noopKey))
        assertError(409, "IDEMPOTENCY_CONFLICT", change("CHANNEL", channelId = firstChannel, key = firstKey, reason = "MAINTENANCE"))
        assertTrue(active().none { it.get("channelId")?.asString() == firstChannel.toString() })
        assertTrue(active().any { it.get("channelId")?.asString() == secondChannel.toString() })
        assertEquals(3, keyCount(firstKey))

        val audit = jdbc.sql(
            """
            SELECT a.actor_id, a.channel_id, a.action, a.trace_id, a.safe_details
            FROM audit_log a JOIN production_pause_state s ON s.id = a.entity_id
            WHERE s.channel_id = ? AND a.entity_type = 'PRODUCTION_PAUSE'
            ORDER BY (a.safe_details->>'revision')::bigint
            """,
        ).param(firstChannel).query { rs, _ ->
            Recorded(
                rs.getObject("actor_id", UUID::class.java), rs.getObject("channel_id", UUID::class.java), rs.getString("action"),
                rs.getString("trace_id"), Contracts.json.readTree(rs.getString("safe_details")),
            )
        }.list()
        assertEquals(listOf(admin.id, otherAdmin.id), audit.map { it.actor })
        assertEquals(listOf("PRODUCTION_PAUSED", "PRODUCTION_RESUMED"), audit.map { it.action })
        assertEquals(listOf("INCIDENT", "RESOLVED"), audit.map { it.details["reason"].asString() })
        assertEquals(listOf("1", "2"), audit.map { it.details["revision"].asString() })
        audit.forEach {
            assertEquals(firstChannel, it.channel)
            assertEquals(setOf("scope", "reason", "revision"), it.details.propertyNames().toSet())
            assertEquals("CHANNEL", it.details["scope"].asString())
            assertFalse(it.traceId == spoofedTrace)
            assertEquals(it.traceId, UUID.fromString(it.traceId).toString())
        }
        assertEquals(2, audit.map { it.traceId }.toSet().size)
    }

    private fun active(): List<JsonNode> {
        val response = request(port, "GET", PATH, *session.headers)
        assertEquals(200, response.statusCode())
        val body = Contracts.json.readTree(response.body())
        assertEquals(setOf("active"), body.propertyNames().toSet())
        return body["active"].values().toList()
    }

    private fun command(
        scope: String, paused: Boolean = true, channelId: UUID? = null, provider: String? = null,
        reason: String = if (paused) "INCIDENT" else "RESOLVED",
    ) = Contracts.json.writeValueAsString(buildMap {
        put("scope", scope)
        put("paused", paused)
        put("reason", reason)
        if (channelId != null) put("channelId", channelId)
        if (provider != null) put("provider", provider)
    })

    private fun change(
        scope: String, paused: Boolean = true, channelId: UUID? = null, provider: String? = null, key: String = randomKey(),
        reason: String = if (paused) "INCIDENT" else "RESOLVED", asSession: TestSession = session,
    ) = post(command(scope, paused, channelId, provider, reason), "Idempotency-Key", key, asSession = asSession)

    private fun post(body: String, vararg headers: String, asSession: TestSession = session) =
        request(port, "POST", PATH, *asSession.headers, *headers, body = body)

    private fun assertChanged(expected: Boolean, response: HttpResponse<String>) {
        assertEquals(200, response.statusCode())
        assertEquals(Contracts.json.readTree("""{"changed":$expected}"""), Contracts.json.readTree(response.body()))
    }

    private fun keyCount(key: String) = jdbc.count("idempotent_requests WHERE idempotency_key = ?", key)

    private fun auditCount(user: TestUser) =
        jdbc.count("audit_log WHERE actor_id = ? AND entity_type = 'PRODUCTION_PAUSE'", user.id)

    private data class ScopeCall(val scope: String, val channelId: UUID? = null, val provider: String? = null)

    private data class Recorded(val actor: UUID, val channel: UUID, val action: String, val traceId: String, val details: JsonNode)

    private companion object {
        const val PATH = "/api/v1/admin/production-pauses"
    }
}
