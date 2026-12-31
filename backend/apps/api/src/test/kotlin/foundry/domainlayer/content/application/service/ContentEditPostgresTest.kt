package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.global.hash.stableHash
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.editContent
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newConversation
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.setContentState
import foundry.support.toBody
import foundry.support.withScene
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.net.Socket
import java.net.http.HttpResponse
import java.text.Normalizer
import java.time.Duration
import java.util.UUID

/** 콘텐츠 편집 API. 저장하는 규칙은 [ContentRevisionPostgresTest] 가 본다. */
@PostgresApiTest
class ContentEditPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var content: UUID

    @BeforeEach
    fun createContent() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        content = newContent(port, session, newTopic(port, session, channel))
    }

    @Test
    fun `edit saves the whole script as a new revision`() {
        val response = edit()
        val saved = response.json("Content")
        assertEquals("\"2\"", response.etag())
        assertEquals(saved, request(port, "GET", "/api/v1/contents/$content", *session.headers).json("Content"))

        val revision = request(port, "GET", "/api/v1/contents/$content/revisions/1", *session.headers).json("Revision")
        assertEquals(sampleDraft.scenes.map { it.narration }, revision["scenes"].values().map { it["narration"].asString() })
        val id = UUID.fromString(revision["revisionId"].asString())
        // 연결 묶음이 없으면 approval-script-v1 이다
        val hash = stableHash("approval-script-v1", "revisionId", "$id", "contentHash", revision["contentHash"].asString())
        assertEquals(hash, revision["scriptSubjectHash"].asString())
        val audit = "audit_log WHERE action = 'CONTENT_REVISION_CREATED' AND entity_id = ? AND actor_id = ?"
        assertEquals(1, jdbc.count(audit, id, owner.id))

        val changed = edit(sampleDraft.withScene(1) { copy(videoPrompt = null) }, ifMatch = "\"2\"")
        assertEquals("\"3\"", changed.etag())
        assertEquals(2, changed.json("Content").at("/currentRevision/revisionNo").asInt())
        assertSaved(2)
    }

    @Test
    fun `equal content is answered as it is`() {
        val saved = edit().json("Content")
        val again = edit(ifMatch = "\"2\"")
        assertEquals(saved, again.json("Content"))
        assertEquals("\"2\"", again.etag())
        // 내용이 같아도 본 버전이 지났으면 거절한다
        assertError(409, "VERSION_CONFLICT", edit())
        assertError(409, "VERSION_CONFLICT", edit(ifMatch = "\"3\""))
        assertSaved(1)
    }

    @Test
    fun `one strong etag is required`() {
        listOf(null, "1", "W/\"1\"", "*", "\"0\"", "\"1\", \"2\"").forEach {
            assertError(400, "VALIDATION_FAILED", edit(ifMatch = it), "If-Match")
        }
        val path = "/api/v1/contents/1-1-1-1-1"
        val badId = request(port, "PATCH", path, *session.headers, "If-Match", "\"1\"", body = sampleDraft.toBody())
        assertError(400, "VALIDATION_FAILED", badId, "contentId")
        assertSaved(0)
    }

    /** 서버와 계약이 같은 본문을 거절한다. `{S}` 는 올바른 장면의 나머지 필드다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """{} | /title,/scenes""",
            """{"title":null,"scenes":null,"version":1} | /title,/scenes,/version""",
            """{"title":["a"],"scenes":{}} | /title,/scenes""",
            """{"title":"제목","scenes":[]} | /scenes""",
            """{"title":"제목","scenes":["a",{}]} | /scenes/0,/scenes/1/durationMs,/scenes/1/narration,/scenes/1/caption""",
            """{"title":"제목","scenes":[{"durationMs":"1",{S},"seq":1}]} | /scenes/0/durationMs,/scenes/0/seq""",
            """{"title":"제목","scenes":[{"durationMs":1.5,{S},"imagePrompt":1,"a/b":1}]} | /scenes/0/durationMs,/scenes/0/imagePrompt,/scenes/0/a~1b""",
            """{"title":" ","scenes":[{"durationMs":0,{S}},{"durationMs":60001,{S},"videoPrompt":""}]} | /title,/scenes/0/durationMs,/scenes/1/durationMs,/scenes/1/videoPrompt""",
            """{"title":"제목","scenes":[{"durationMs":4294967297,{S}}]} | /scenes/0/durationMs""",
        ],
    )
    fun `wrong fields are named by their place`(body: String, paths: String) {
        val sent = body.replace("{S}", """"narration":"말","caption":"자막"""")
        val contract = Contracts.violations(Contracts.openApiSchema("ContentEdit"), Contracts.json.readTree(sent))
        assertTrue(contract.isNotEmpty(), sent)
        assertError(400, "VALIDATION_FAILED", edit(sent), *paths.split(",").toTypedArray())
        assertSaved(0)
    }

    /** 객체마다가 아니라 본문 전체에서 열 개까지다. 응답이 요청만큼 커지지 않는다. */
    @Test
    fun `unknown fields are listed up to ten`() {
        val scene = (1..6).joinToString(",", "{", "}") { "\"x$it\":1" }
        val refused = edit("""{"title":"제목","scenes":[$scene,$scene,$scene]}""")
        val reasons = refused.json("Error", 400)["details"].values().map { it["reason"].asString() }
        assertEquals(10, reasons.count { it == "모르는 필드입니다" })
        assertSaved(0)
    }

    /** 이름 대신 그 필드가 든 객체의 위치를 답한다. 본문 자체의 위치는 빈 문자열이다. */
    @Test
    fun `long unknown names are not repeated in the answer`() {
        val scene = """{"durationMs":1,"narration":"말","caption":"자막","${"y".repeat(101)}":1}"""
        val refused = edit("""{"title":"제목","${"x".repeat(101)}":1,"${"x".repeat(100)}":1,"scenes":[$scene]}""")
        assertError(400, "VALIDATION_FAILED", refused, "", "/${"x".repeat(100)}", "/scenes/0")
        assertSaved(0)
    }

    /** 계약의 schema 로 적을 수 없거나 길이만 다른 규칙이다. */
    @Test
    fun `text that cannot be stored is a bad request`() {
        val scene = sampleDraft.scenes[0]
        val draft = RevisionDraft(
            "두\n줄",
            listOf(
                scene.copy(narration = "가".repeat(1001), caption = "가".repeat(501), imagePrompt = "가".repeat(2001)),
                scene.copy(narration = "탭\t", caption = Normalizer.normalize("자막", Normalizer.Form.NFD), videoPrompt = "\u0000"),
            ),
        )
        assertError(
            400, "VALIDATION_FAILED", edit(draft), "/title", "/scenes/0/narration", "/scenes/0/caption",
            "/scenes/0/imagePrompt", "/scenes/1/narration", "/scenes/1/caption", "/scenes/1/videoPrompt",
        )
        // 검수하는 사람에게 보이지 않는 글자
        val hidden = RevisionDraft(
            "제목\u202E",
            listOf(scene.copy(narration = "말\uDB40\uDC41", caption = "자막\u2066", imagePrompt = "그림\u202A", videoPrompt = "\u2069영상")),
        )
        assertError(
            400, "VALIDATION_FAILED", edit(hidden), "/title", "/scenes/0/narration", "/scenes/0/caption",
            "/scenes/0/imagePrompt", "/scenes/0/videoPrompt",
        )
        // 장면이 많으면 장면마다의 이유를 모두 적지 않는다
        assertError(400, "VALIDATION_FAILED", edit(draft.copy(title = "제목", scenes = List(61) { draft.scenes[0] })), "/scenes")
        assertSaved(0)
    }

    @Test
    fun `longest korean script fits`() {
        val scene = sampleDraft.scenes[0].copy(
            durationMs = 60_000, narration = "가".repeat(1000), caption = "나".repeat(500),
            imagePrompt = "다".repeat(2000), videoPrompt = "라".repeat(2000),
        )
        val longest = RevisionDraft("제".repeat(100), List(60) { scene })
        assertTrue(longest.toBody().toByteArray().size > 900_000)
        assertEquals(60, edit(longest).json("Content").at("/currentRevision/sceneCount").asInt())
        assertSaved(1)
    }

    @Test
    fun `body may be one mebibyte`() {
        val body = sampleDraft.toBody()
        val exact = body + " ".repeat(1_048_576 - body.toByteArray().size)
        assertError(400, "VALIDATION_FAILED", edit("$exact "), "")
        assertSaved(0)
        edit(exact).json("Content")
        assertSaved(1)
    }

    @Test
    fun `states that cannot change refuse the edit`() {
        edit().json("Content")
        val changed = sampleDraft.copy(title = "다른 제목")
        ContentState.entries.filter { it.afterNewRevision() == null }.forEach {
            jdbc.setContentState(content, it)
            val refused = edit(changed, ifMatch = "\"2\"")
            assertError(409, "CONTENT_STATE_CONFLICT", refused)
            assertTrue(it.name in refused.body(), refused.body())
        }
        assertSaved(1)
    }

    /** 본문이 틀려도 권한을 먼저 답한다. */
    @Test
    fun `editors edit and others are told before the body is read`() {
        val viewer = member("VIEWER")
        listOf(sampleDraft.toBody(), "{").forEach { assertError(403, "CHANNEL_ACCESS_DENIED", edit(it, session = viewer)) }
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val missing = listOf(content, UUID.randomUUID()).map { edit("{", session = stranger, content = it) }
        missing.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, missing.map(::errorWithoutTraceId).toSet().size)
        assertSaved(0)
        edit(session = member("EDITOR")).json("Content")
        assertSaved(1)
    }

    /** 본문을 다 보내지 않은 요청은 답을 받지 못하고 자리를 잡고 있다. 자리는 넷이다. */
    @Test
    fun `fifth edit at once is refused until one leaves`() {
        val conversation = newConversation(port, session, channel)
        val waiting = List(5) { openUnfinished() }
        try {
            fun refused() = waiting.filter { it.getInputStream().available() > 0 }
            await().atMost(Duration.ofSeconds(10)).until { refused().isNotEmpty() }
            val refused = refused().single()
            val answer = refused.getInputStream().bufferedReader().readLine()
            assertTrue(" 409 " in answer, answer)
            assertError(409, "CONTENT_STATE_CONFLICT", edit())
            // 답변 가져오기도 같은 자리를 쓴다
            val imports = "/api/v1/conversations/$conversation/imports"
            val imported = request(port, "POST", imports, *session.headers, "Idempotency-Key", randomKey(), body = "{}")
            assertError(409, "ANSWER_IN_PROGRESS", imported)
            // 편집할 수 없는 사용자는 자리도 보기 전에 거절해, 자리를 차지하지 못한다
            assertError(403, "CHANNEL_ACCESS_DENIED", edit(session = member("VIEWER")))
            (waiting - refused).first().close()
            // 끊긴 것을 서버가 알아챈 뒤에 자리가 빈다
            await().atMost(Duration.ofSeconds(10)).until { edit("{}").statusCode() == 400 }
        } finally {
            waiting.forEach(Socket::close)
        }
        assertSaved(0)
    }

    @Test
    fun `role lost while the body arrives refuses the edit`() {
        val editor = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "EDITOR") }
        val body = sampleDraft.toBody().toByteArray()
        val waiting = List(4) { openUnfinished(editor.openSession(port), body.size) }
        try {
            // 자리가 모두 찼으면 네 요청은 첫 권한 확인을 지났다
            await().atMost(Duration.ofSeconds(10)).until { edit("{}").statusCode() == 409 }
            jdbc.sql("UPDATE channel_members SET role = 'VIEWER' WHERE user_id = ?").param(editor.id).update()
            waiting.forEach { it.getOutputStream().write(body, 1, body.size - 1) }
            waiting.forEach {
                val answer = it.getInputStream().bufferedReader().readLine()
                assertTrue(" 403 " in answer, answer)
            }
        } finally {
            waiting.forEach(Socket::close)
        }
        assertSaved(0)
    }

    private fun edit(
        draft: RevisionDraft = sampleDraft,
        ifMatch: String? = "\"1\"",
        session: TestSession = this.session,
    ) = edit(draft.toBody(), ifMatch, session)

    private fun edit(
        body: String,
        ifMatch: String? = "\"1\"",
        session: TestSession = this.session,
        content: UUID = this.content,
    ) = editContent(port, session, content, body, ifMatch)

    private fun member(role: String): TestSession =
        jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)

    private fun HttpResponse<String>.etag(): String = headers().firstValue("ETag").orElseThrow()

    /** 커밋된 revision 의 수. 거절한 편집은 콘텐츠의 버전도 올리지 않는다. */
    private fun assertSaved(revisions: Int) {
        assertEquals(revisions, jdbc.count("content_revisions WHERE content_id = ?", content))
        assertEquals(1, jdbc.count("contents WHERE id = ? AND version = ?", content, revisions + 1))
    }

    /** 본문의 첫 바이트만 보낸다. */
    private fun openUnfinished(session: TestSession = this.session, length: Int = 100) = Socket("127.0.0.1", port).apply {
        val head = listOf(
            "PATCH /api/v1/contents/$content HTTP/1.1", "Host: 127.0.0.1", "Cookie: ${session.cookie}",
            "X-CSRF-Token: ${session.csrfToken}", "If-Match: \"1\"", "Content-Type: application/json",
            "Content-Length: $length", "", "{",
        )
        getOutputStream().write(head.joinToString("\r\n").toByteArray())
    }
}
