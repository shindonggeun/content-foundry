package foundry.domainlayer.channel.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.createChannel
import foundry.support.newChannel
import foundry.support.randomSlug
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.util.UUID

/** P1-15 의 채널 부분: 멤버가 아닌 채널은 있는지도 알 수 없다. */
@PostgresApiTest
class ChannelAccessPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val access: ChannelAccess,
) {
    @Test
    fun `list has only the channels of the caller`() {
        val (first, second) = List(2) { jdbc.addUser(passwords, admin = true) }
        val mine = newChannel(port, first.openSession(port))
        val theirs = newChannel(port, second.openSession(port))
        // 관리자도 멤버가 아닌 채널은 볼 수 없다
        assertEquals(listOf(mine), first.listedChannels())
        assertEquals(listOf(theirs), second.listedChannels())

        val viewer = jdbc.addUser(passwords)
        assertEquals(emptyList<UUID>(), viewer.listedChannels())
        jdbc.addMember(theirs, viewer, "VIEWER")
        assertEquals(listOf(theirs), viewer.listedChannels())
    }

    @Test
    fun `pages follow the slug order without gaps or repeats`() {
        val admin = jdbc.addUser(passwords, admin = true)
        val session = admin.openSession(port)
        val slugs = List(5) { randomSlug() }
        slugs.forEach { assertEquals(201, createChannel(port, session, slug = it).statusCode()) }

        val seen = mutableListOf<String>()
        var cursor: String? = null
        val sizes = mutableListOf<Int>()
        do {
            val page = list(session, "?limit=2" + cursor?.let { "&cursor=$it" }.orEmpty())
            assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ChannelPage"), page))
            val items = page["items"].values().map { it["slug"].asString() }
            seen += items
            sizes += items.size
            cursor = page["nextCursor"].takeUnless { it.isNull }?.asString()
        } while (cursor != null)

        assertEquals(listOf(2, 2, 1), sizes)
        assertEquals(slugs.toSet(), seen.toSet())
        assertEquals(slugs.size, seen.size)
        assertEquals(slugs.size, list(session, "?limit=5")["items"].size())
        assertEquals(true, list(session, "?limit=5")["nextCursor"].isNull, "남은 채널이 없으면 null 이다")
    }

    @Test
    fun `only an admin creates a channel and becomes its owner`() {
        val member = jdbc.addUser(passwords)
        val slug = randomSlug()
        assertError(403, "CHANNEL_ACCESS_DENIED", createChannel(port, member.openSession(port), slug = slug))
        assertEquals(0, jdbc.count("channels WHERE slug = ?", slug))
        assertEquals(0, jdbc.count("idempotent_requests WHERE actor_id = ?", member.id))

        val admin = jdbc.addUser(passwords, admin = true)
        val channel = newChannel(port, admin.openSession(port))
        assertEquals(
            1, jdbc.count("channel_members WHERE channel_id = ? AND user_id = ? AND role = 'OWNER'", channel, admin.id),
        )
    }

    @Test
    fun `membership decides access to a channel`() {
        val owner = jdbc.addUser(passwords, admin = true)
        val channel = newChannel(port, owner.openSession(port))
        val viewer = jdbc.addUser(passwords)
        jdbc.addMember(channel, viewer, "VIEWER")

        access.require(owner.actor(), channel, ChannelAction.START_JOB)
        access.require(viewer.actor(), channel, ChannelAction.VIEW)
        listOf(ChannelAction.START_JOB, ChannelAction.IMPORT_ASSET).forEach {
            assertThrows(ActionNotAllowedException::class.java) { access.require(viewer.actor(), channel, it) }
        }
        val stranger = jdbc.addUser(passwords, admin = true)
        listOf(channel, UUID.randomUUID()).forEach {
            assertThrows(ResourceNotFoundException::class.java) { access.require(stranger.actor(), it, ChannelAction.VIEW) }
        }
    }

    @Test
    fun `each caller sees only their own role as it is now`() {
        val owner = jdbc.addUser(passwords, admin = true)
        val session = owner.openSession(port)
        val created = Contracts.json.readTree(createChannel(port, session).body())
        assertEquals("OWNER", created["myRole"].asString())
        val channel = UUID.fromString(created["channelId"].asString())
        val others = listOf("VIEWER", "EDITOR", "REVIEWER").map { role ->
            val member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
            assertEquals(role, roleIn(channel, member))
            member
        }
        assertEquals("OWNER", roleIn(channel, session), "다른 멤버가 늘어도 내 역할과 채널 수는 그대로다")

        // 같은 사람도 채널마다 역할이 다르다
        val another = newChannel(port, jdbc.addUser(passwords, admin = true).openSession(port))
        jdbc.addMember(another, owner, "VIEWER")
        val mine = list(session)["items"].values().associate { it["channelId"].asString() to it["myRole"].asString() }
        assertEquals(mapOf("$channel" to "OWNER", "$another" to "VIEWER"), mine)

        jdbc.sql("UPDATE channel_members SET role = 'EDITOR' WHERE channel_id = ? AND role = 'VIEWER'").param(channel).update()
        assertEquals("EDITOR", roleIn(channel, others.first()), "로그인한 채로 바뀐 역할이 다음 조회에 나온다")

        jdbc.sql("UPDATE channels SET archived_at = now() WHERE id = ?").param(channel).update()
        assertEquals("EDITOR", roleIn(channel, others.first(), "?archived=true"))
    }

    private fun roleIn(channel: UUID, session: TestSession, query: String = ""): String = list(session, query)["items"]
        .values().single { it["channelId"].asString() == "$channel" }["myRole"].asString()

    private fun list(session: TestSession, query: String = ""): JsonNode {
        val response = request(port, "GET", "/api/v1/channels$query", *session.headers)
        assertEquals(200, response.statusCode(), response.body())
        return Contracts.json.readTree(response.body())
    }

    private fun TestUser.listedChannels(): List<UUID> =
        list(openSession(port))["items"].values().map { UUID.fromString(it["channelId"].asString()) }

    private fun TestUser.actor() = Actor(id, loginId, admin = false)
}
