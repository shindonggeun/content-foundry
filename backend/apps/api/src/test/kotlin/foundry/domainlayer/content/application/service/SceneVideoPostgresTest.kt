package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.newChannel
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

@PostgresApiTest
class SceneVideoPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
    private val contents: ContentStore,
    private val approvals: ScriptApprovals,
) {
    @Test
    fun `selection changes the plan input only and keeps the approved script`() {
        val owner = jdbc.addUser(passwords, admin = true)
        val session = owner.openSession(port)
        val channel = newChannel(port, session)
        val script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = true), channel)
        val revision = script.edit()
        val approval = script.decide(revision)
        val scenes = checkNotNull(contents.findRevisionByMember(script.content, 1, owner.id)).scenes
        fun path(id: UUID) = "/api/v1/revisions/${revision.id}/scenes/$id"
        fun get(id: UUID, user: TestSession = session) =
            request(port, "GET", "${path(id)}/video-prompt", *user.headers)
        val first = scenes.first().id
        val other = get(scenes.last().id).body()
        val initial = get(first)
        assertEquals(200, initial.statusCode(), initial.body())
        assertEquals("MUSE", Contracts.json.readTree(initial.body()).at("/selection/tool").asString())
        val tag = initial.headers().firstValue("ETag").orElseThrow()
        fun put(user: TestSession, tool: String, version: String = tag) = request(
            port, "PUT", "${path(first)}/video-tool", *user.headers, "If-Match", version,
            body = """{"tool":"$tool"}""",
        )
        val user = jdbc.addUser(passwords)
        val viewer = user.openSession(port)
        assertEquals(404, get(first, viewer).statusCode())
        assertEquals(404, get(UUID.randomUUID()).statusCode())
        jdbc.addMember(channel, user, "VIEWER")
        assertEquals(403, put(viewer, "GOOGLE_FLOW").statusCode())
        assertEquals(400, put(session, "MUSE", "*").statusCode())
        assertEquals(422, put(session, "SELF_HOSTED").statusCode())
        val editor = jdbc.addUser(passwords)
        jdbc.addMember(channel, editor, "EDITOR")
        val saved = put(editor.openSession(port), "GOOGLE_FLOW")
        assertEquals(200, saved.statusCode(), saved.body())
        val updated = saved.headers().firstValue("ETag").orElseThrow()
        assertNotEquals(tag, updated)
        assertEquals(409, put(session, "MUSE").statusCode())
        assertEquals(saved.body(), put(session, "GOOGLE_FLOW", updated).body())
        assertEquals(saved.body(), get(first).body())
        assertEquals(other, get(scenes.last().id).body())
        assertEquals(approval, approvals.findEffective(channel, revision.id)?.id)
        assertEquals(revision.contentHash, contents.findByMember(script.content, owner.id)?.currentRevision?.contentHash)
        val tools = request(port, "GET", "/api/v1/video-tools", *session.headers)
        assertEquals(4, Contracts.json.readTree(tools.body()).size())
    }
}
