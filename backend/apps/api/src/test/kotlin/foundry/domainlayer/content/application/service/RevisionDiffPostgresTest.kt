package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.editContent
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.toBody
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.util.UUID

/** P2-19: revision 차이 조회. 견주는 규칙은 `RevisionDiffTest` 가 본다. */
@PostgresApiTest
class RevisionDiffPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var content: UUID
    private var revisions = 0

    @BeforeEach
    fun createContent() {
        session = jdbc.addUser(passwords, admin = true).openSession(port)
        channel = newChannel(port, session)
        content = newContent(port, session, newTopic(port, session, channel))
        save(sampleDraft)
    }

    @Test
    fun `diff names both revisions and their scenes`() {
        val changed = sampleDraft.withScene(1) { copy(caption = "새 자막") }
        save(changed.copy(title = "다른 제목", scenes = changed.scenes + changed.scenes[0]))
        val diff = diff(from = 1, to = 2)
        assertEquals(listOf(1, 2), listOf(diff["from"], diff["to"]).map { it["revisionNo"].asInt() })
        assertTrue(diff["titleChanged"].asBoolean() && !diff["identical"].asBoolean())
        val scenes = diff["scenes"].values().toList()
        assertEquals(listOf("1 UNCHANGED []", "2 CHANGED [caption]", "3 ADDED []"), scenes.map(::describe))
        assertEquals(sceneIds(1) + null, scenes.map { it["fromSceneId"].stringValue(null) })
        assertEquals(sceneIds(2), scenes.map { it["toSceneId"].asString() })

        assertTrue(diff(from = 2, to = 1)["scenes"].values().last()["toSceneId"].isNull)
        assertTrue(diff(from = 2, to = 2)["identical"].asBoolean())
    }

    @Test
    fun `members read it and others see nothing`() {
        val other = newContent(port, session, newTopic(port, session, channel))
        val outsider = jdbc.addUser(passwords, admin = true).openSession(port)
        val missing = listOf(
            get("1/diff?from=2"), get("2/diff?from=1"), get("1/diff?from=1", content = other),
            get("1/diff?from=1", content = UUID.randomUUID()), get("1/diff?from=1", session = outsider),
        )
        missing.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, missing.map(::errorWithoutTraceId).toSet().size)

        val viewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }
        get("1/diff?from=1", session = viewer.openSession(port)).json("RevisionDiff")
    }

    @ParameterizedTest
    @CsvSource("1/diff, from", "1/diff?from=, from", "1/diff?from=0, from", "1/diff?from=01, from", "0/diff?from=1, revisionNo")
    fun `numbers are plain and positive`(path: String, field: String) =
        assertError(400, "VALIDATION_FAILED", get(path), field)

    private fun save(draft: RevisionDraft) {
        val saved = editContent(port, session, content, draft.toBody(), ifMatch = "\"${++revisions}\"")
        assertEquals(revisions, saved.json("Content").at("/currentRevision/revisionNo").asInt())
    }

    private fun get(path: String, session: TestSession = this.session, content: UUID = this.content) =
        request(port, "GET", "/api/v1/contents/$content/revisions/$path", *session.headers)

    private fun diff(from: Int, to: Int): JsonNode = get("$to/diff?from=$from").json("RevisionDiff")

    private fun sceneIds(revisionNo: Int): List<String> =
        get("$revisionNo").json("Revision")["scenes"].values().map { it["sceneId"].asString() }

    private fun describe(scene: JsonNode): String =
        "${scene["seq"].asInt()} ${scene["change"].asString()} ${scene["changedFields"].values().map { it.asString() }}"
}
