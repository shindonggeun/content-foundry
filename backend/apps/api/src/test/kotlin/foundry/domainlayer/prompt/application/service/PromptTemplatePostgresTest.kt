package foundry.domainlayer.prompt.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.newConversation
import foundry.support.randomKey
import foundry.support.readEvents
import foundry.support.request
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 프롬프트 템플릿과 채널 말투(ADR-053). DB 제약은 `PostgresMigrationTest`, 채우는 규칙은 [PromptComposerTest] 가 본다. */
@PostgresApiTest
@ExtendWith(OutputCaptureExtension::class)
class PromptTemplatePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
    }

    /** 앱이 거절할 글을 migration 이 넣으면 이름만 고쳐도 저장되지 않는다. */
    @Test
    fun `new channel has five default templates that the app can save`() {
        val items = list()["items"].values().toList()
        val expected = listOf(
            Triple("소재 뽑기", listOf("주제"), listOf("채널_시청자")),
            Triple("도입부", listOf("소재"), listOf("채널_말투", "채널_시청자", "채널_피할표현")),
            Triple("45초 대본", listOf("소재", "근거"), listOf("채널_목표길이", "채널_말투", "채널_시청자", "채널_피할표현")),
            Triple("장면 나누기", listOf("대본"), listOf("채널_장면수", "채널_목표길이")),
            Triple("글자 없는 이미지·영상 프롬프트", listOf("장면", "화풍"), emptyList()),
        )
        val templates = items.map { get("/api/v1/prompt-templates/${it["templateId"].asString()}").template(version = 1) }
        assertEquals(expected, templates.map { Triple(it["name"].asString(), it.names("variables"), it.names("channelVariables")) })
        templates.forEach {
            val copied = create(it["name"].asString(), it["body"].asString())
            assertEquals(201, copied.statusCode(), copied.body())
        }
    }

    @Test
    fun `created template is stored once for a key`() {
        val key = randomKey()
        val created = create("이름", "{{주제}} {{채널_말투}}", key)
        assertEquals(201, created.statusCode(), created.body())
        val template = Contracts.json.readTree(created.body()).valid("PromptTemplate")
        val path = "/api/v1/prompt-templates/${template["templateId"].asString()}"
        assertEquals(path, created.headers().firstValue("Location").orElseThrow())
        assertEquals(template, get(path).template(version = 1))
        assertEquals(created.body(), create("이름", "{{주제}} {{채널_말투}}", key).body())
        assertError(409, "IDEMPOTENCY_CONFLICT", create("다른 이름", "본문", key))
        assertError(422, "UNPROCESSABLE_REQUEST", create("이름", "{{ {{채널_없음}}"), "/body")
        assertEquals(6, jdbc.count("prompt_templates WHERE channel_id = ?", channel))
        assertEquals(listOf("PROMPT_TEMPLATE_CREATED"), audits())
    }

    /** 이전 메시지가 가리키는 이름과 본문, 채운 글은 템플릿과 말투를 바꿔도 그대로다. */
    @Test
    fun `message keeps the version and the text it was sent with`() {
        saveStyle(0, "첫 말투").style(version = 1)
        val template = newTemplate("첫 이름", "{{주제}} / {{채널_말투}}")
        val conversation = newConversation(port, session, channel)
        val key = randomKey()
        val preview = preview(template, 1, """{"주제":"우주"}""")
        assertEquals("우주 / 첫 말투", preview["text"].asString())
        val message = message(template, 1, """{"주제":"우주"}""", preview["textHash"].asString())
        val sent = send(conversation, message, key).events()

        assertEquals(1, save(template, 1, "첫 이름", "{{주제}} / {{채널_말투}}").template(version = 1)["version"].asInt())
        save(template, 1, "새 이름", "새 본문").template(version = 2)
        saveStyle(1, "새 말투").style(version = 2)
        archive(template).template(version = 2)

        val detail = get("/api/v1/conversations/$conversation").json("ConversationDetail")
        val question = detail["messages"].values().first()
        assertEquals("우주 / 첫 말투", question["text"].asString())
        assertEquals("""{"templateId":"$template","version":1}""", question["template"].toString())
        assertTrue(detail.at("/messages/1/template").isNull)
        assertEquals("첫 이름", detail.at("/conversation/title").asString())
        val first = get("/api/v1/prompt-templates/$template/versions/1").json("PromptTemplate")
        assertEquals("첫 이름" to "{{주제}} / {{채널_말투}}", first["name"].asString() to first["body"].asString())

        // 템플릿을 보관하고 말투를 바꾼 뒤에 다시 보내도 저장된 상태를 받는다
        assertEquals(sent.last(), send(conversation, message, key).events().last())
        assertEquals(2, jdbc.count("conversation_messages WHERE conversation_id = ?", conversation))
        assertEquals(
            listOf(
                "WRITING_STYLE_CHANGED", "PROMPT_TEMPLATE_CREATED", "PROMPT_TEMPLATE_CHANGED", "WRITING_STYLE_CHANGED",
                "PROMPT_TEMPLATE_ARCHIVED",
            ),
            audits(),
        )
    }

    @Test
    fun `refused template message stores nothing`() {
        val template = newTemplate("이름", "{{주제}} {{근거}} {{채널_말투}}")
        val conversation = newConversation(port, session, channel)
        val key = randomKey()
        fun send(variables: String, textHash: String? = null) =
            send(conversation, message(template, 1, variables, textHash), key)
        assertError(
            422, "UNPROCESSABLE_REQUEST", send("""{"주제":"가","제목":"나"}"""),
            "/template/variables/근거", "/template/variables/제목", "/template/variables/채널_말투",
        )
        saveStyle(0, "첫 말투").style(version = 1)
        val variables = """{"주제":"가","근거":"나"}"""
        val seen = preview(template, 1, variables)["textHash"].asString()
        saveStyle(1, "새 말투").style(version = 2)
        assertError(409, "VERSION_CONFLICT", send(variables, seen))
        assertEquals(0, jdbc.count("conversation_messages WHERE conversation_id = ?", conversation))
        assertEquals(0, jdbc.count("idempotent_requests WHERE idempotency_key = ?", key))

        assertEquals("가 나 새 말투", send(variables).events().first().at("/userMessage/text").asString())
    }

    @Test
    fun `one of two concurrent saves wins`() {
        val template = newTemplate()
        val saves = concurrently(2) { save(template, 1, "이름 $it", "본문 $it") }
        assertEquals(listOf(200, 409), saves.map { it.statusCode() }.sorted())
        assertError(409, "VERSION_CONFLICT", saves.single { it.statusCode() == 409 })
        val current = get("/api/v1/prompt-templates/$template").template(version = 2)
        assertEquals(saves.single { it.statusCode() == 200 }.template(version = 2), current)
        assertError(409, "VERSION_CONFLICT", save(template, 1, "이름", "본문"))

        val styles = concurrently(2) { saveStyle(0, "말투 $it") }
        assertEquals(listOf(200, 409), styles.map { it.statusCode() }.sorted())
        assertError(409, "VERSION_CONFLICT", styles.single { it.statusCode() == 409 })
        assertEquals(1, jdbc.count("channel_writing_styles WHERE channel_id = ?", channel))
    }

    /** 순서를 고정한다: 보관하는 트랜잭션이 끝나기를 기다렸다가 그 결과를 따른다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `save waits for the archiving transaction`(commits: Boolean) {
        val template = newTemplate()
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().use {
                it.executeUpdate("UPDATE prompt_templates SET archived_at = now() WHERE id = '$template'")
            }
            val response = CompletableFuture.supplyAsync { save(template, 1, "새 이름", "새 본문") }
            await().atMost(Duration.ofSeconds(20)).until { holder.blocksAnother() }
            if (commits) holder.commit() else holder.rollback()
            val saved = response.get(20, TimeUnit.SECONDS)
            if (commits) assertError(422, "UNPROCESSABLE_REQUEST", saved, "templateId") else saved.template(version = 2)
        }
        assertEquals(if (commits) 1 else 2, jdbc.count("prompt_template_versions WHERE template_id = ?", template))
    }

    @Test
    fun `archived templates leave the list and come back`() {
        val template = newTemplate("보관할 것")
        val first = archive(template).template(version = 1)
        assertEquals(first, archive(template).template(version = 1), "다시 보내도 처음 보관한 시각이다")
        assertFalse(first["archivedAt"].isNull)
        val archived = list("?archived=true")["items"].values().single()
        assertEquals("$template", archived["templateId"].asString())
        // ETag 는 그대로지만 보관 상태가 바뀌었으므로 304 로 답하지 않는다
        val read = request(port, "GET", "/api/v1/prompt-templates/$template", *session.headers, "If-None-Match", "\"1\"")
        assertEquals(first, read.template(version = 1))
        assertError(422, "UNPROCESSABLE_REQUEST", previewResponse(template, 1, "{}"), "templateId")
        val conversation = newConversation(port, session, channel)
        assertError(422, "UNPROCESSABLE_REQUEST", send(conversation, message(template, 1, "{}")), "/template/templateId")

        repeat(2) { assertTrue(restore(template).template(version = 1)["archivedAt"].isNull) }
        assertEquals(listOf("CREATED", "ARCHIVED", "RESTORED").map { "PROMPT_TEMPLATE_$it" }, audits())

        val page = list("?limit=4")
        val rest = list("?limit=4&cursor=${page["nextCursor"].asString()}")
        val names = (page["items"].values() + rest["items"].values()).map { it["name"].asString() }
        assertEquals("보관할 것" to 6, names.first() to names.toSet().size)
        assertTrue(rest["nextCursor"].isNull)
    }

    /** 다른 채널의 템플릿인지 없는 템플릿인지 구분할 수 없다. */
    @Test
    fun `template of another channel looks like a missing one`() {
        val template = newTemplate()
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val refused = listOf(template, UUID.randomUUID()).flatMap { id ->
            listOf(
                get("/api/v1/prompt-templates/$id", stranger),
                get("/api/v1/prompt-templates/$id/versions/1", stranger),
                previewResponse(id, 1, "{}", stranger),
                save(id, 1, "이름", "본문", stranger),
                archive(id, stranger),
                restore(id, stranger),
            )
        } + listOf(channel, UUID.randomUUID()).flatMap { id ->
            listOf(
                get("/api/v1/channels/$id/prompt-templates", stranger),
                get("/api/v1/channels/$id/writing-style", stranger),
                create("이름", "본문", session = stranger, channel = id),
                saveStyle(0, "말투", stranger, id),
            )
        } + get("/api/v1/prompt-templates/$template/versions/2")
        refused.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)

        // 두 채널의 멤버여도 대화와 채널이 다른 템플릿은 쓸 수 없다
        val conversation = newConversation(port, session, newChannel(port, session))
        val sent = listOf(template, UUID.randomUUID()).map { send(conversation, message(it, 1, "{}")) }
        sent.forEach { assertError(422, "UNPROCESSABLE_REQUEST", it, "/template/templateId") }
        assertEquals(1, sent.map(::errorWithoutTraceId).toSet().size)
        assertEquals(0, jdbc.count("conversation_messages WHERE conversation_id = ?", conversation))
        assertEquals(1, jdbc.count("prompt_template_versions WHERE template_id = ?", template))
    }

    @Test
    fun `editors change templates and only the owner changes the style`() {
        val template = newTemplate()
        val (viewer, editor) = listOf("VIEWER", "EDITOR").map { role ->
            jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
        }
        assertEquals(200, previewResponse(template, 1, "{}", viewer).statusCode())
        listOf(
            create("이름", "본문", session = viewer), save(template, 1, "이름", "새 본문", viewer),
            archive(template, viewer), restore(template, viewer),
            saveStyle(0, "말투", viewer), saveStyle(0, "말투", editor),
        ).forEach { assertError(403, "CHANNEL_ACCESS_DENIED", it) }
        save(template, 1, "이름", "새 본문", editor).template(version = 2)
        get("/api/v1/channels/$channel/writing-style", editor).style(version = 0)
    }

    /** 저장한 적이 없는 것과 처음 저장한 것을 버전 0 과 1 로 구분한다. */
    @Test
    fun `writing style starts empty and adds a version for each change`() {
        val empty = get("/api/v1/channels/$channel/writing-style").style(version = 0)
        assertTrue(empty["style"].isNull && empty["updatedAt"].isNull)
        assertError(409, "VERSION_CONFLICT", saveStyle(1, "말투"))
        val saved = saveStyle(0, "말투\n둘째 줄").style(version = 1)
        assertEquals("""{"tone":"말투\n둘째 줄","audience":"시청자","avoid":["쉼표, \"따옴표\"","{중괄호}"]}""", saved["style"].toString())
        assertEquals(saved, saveStyle(1, "말투\n둘째 줄").style(version = 1), "같은 값은 버전을 올리지 않는다")
        assertEquals(saved, get("/api/v1/channels/$channel/writing-style").style(version = 1))
        assertError(409, "VERSION_CONFLICT", saveStyle(0, "말투"))
        saveStyle(1, "새 말투").style(version = 2)
        assertEquals(List(2) { "WRITING_STYLE_CHANGED" }, audits())
    }

    /** PostgreSQL 은 제약이 거절한 행을 오류 문장에 그대로 적는다. */
    @Test
    fun `text that cannot be stored is not logged`(output: CapturedOutput) {
        val name = "refuse_${randomKey().filter(Char::isLetterOrDigit)}"
        val columns = mapOf("prompt_template_versions" to "body", "channel_writing_styles" to "tone")
        columns.forEach { (table, column) ->
            jdbc.sql("ALTER TABLE $table ADD CONSTRAINT $name CHECK ($column <> '비밀 글') NOT VALID").update()
        }
        try {
            assertError(500, "INTERNAL_ERROR", create("비밀 이름", "비밀 글"))
            assertError(500, "INTERNAL_ERROR", save(newTemplate(), 1, "비밀 이름", "비밀 글"))
            assertError(500, "INTERNAL_ERROR", saveStyle(0, "비밀 글"))
        } finally {
            columns.keys.forEach { jdbc.sql("ALTER TABLE $it DROP CONSTRAINT $name").update() }
        }
        assertFalse("비밀" in output.all, output.all)
        assertNotEquals("", output.all)
    }

    private fun newTemplate(name: String = "이름", body: String = "본문"): UUID {
        val created = create(name, body)
        assertEquals(201, created.statusCode(), created.body())
        return UUID.fromString(Contracts.json.readTree(created.body())["templateId"].asString())
    }

    private fun create(
        name: String,
        body: String,
        key: String = randomKey(),
        session: TestSession = this.session,
        channel: UUID = this.channel,
    ) = request(
        port, "POST", "/api/v1/channels/$channel/prompt-templates", *session.headers, "Idempotency-Key", key,
        body = Contracts.json.writeValueAsString(mapOf("name" to name, "body" to body)),
    )

    private fun save(template: UUID, version: Int, name: String, body: String, session: TestSession = this.session) =
        request(
            port, "PUT", "/api/v1/prompt-templates/$template", *session.headers, "If-Match", "\"$version\"",
            body = Contracts.json.writeValueAsString(mapOf("name" to name, "body" to body)),
        )

    private fun archive(template: UUID, session: TestSession = this.session) =
        request(port, "PUT", "/api/v1/prompt-templates/$template/archive", *session.headers)

    private fun restore(template: UUID, session: TestSession = this.session) =
        request(port, "DELETE", "/api/v1/prompt-templates/$template/archive", *session.headers)

    private fun saveStyle(version: Int, tone: String, session: TestSession = this.session, channel: UUID = this.channel) =
        request(
            port, "PUT", "/api/v1/channels/$channel/writing-style", *session.headers, "If-Match", "\"$version\"",
            body = Contracts.json.writeValueAsString(
                mapOf("tone" to tone, "audience" to "시청자", "avoid" to listOf("쉼표, \"따옴표\"", "{중괄호}")),
            ),
        )

    private fun previewResponse(template: UUID, version: Int, variables: String, session: TestSession = this.session) =
        request(
            port, "POST", "/api/v1/prompt-templates/$template/versions/$version/preview", *session.headers,
            body = """{"variables":$variables}""",
        )

    private fun preview(template: UUID, version: Int, variables: String) =
        previewResponse(template, version, variables).json("PromptPreview")

    private fun message(template: UUID, version: Int, variables: String, textHash: String? = null): String {
        val seen = textHash?.let { ""","textHash":"$it"""" } ?: ""
        return """{"template":{"templateId":"$template","version":$version,"variables":$variables$seen}}"""
    }

    private fun send(conversation: UUID, body: String, key: String = randomKey()) = request(
        port, "POST", "/api/v1/conversations/$conversation/messages", *session.headers, "Idempotency-Key", key, body = body,
    )

    private fun get(path: String, session: TestSession = this.session) = request(port, "GET", path, *session.headers)

    private fun list(query: String = "") =
        get("/api/v1/channels/$channel/prompt-templates$query").json("PromptTemplatePage")

    private fun HttpResponse<String>.events(): List<JsonNode> {
        assertEquals(200, statusCode(), body())
        return readEvents(body()).mapNotNull { it.second }
    }

    /** 200 이고 계약에 맞으며 본문과 ETag 가 [version] 이다. */
    private fun HttpResponse<String>.template(version: Int) = versioned("PromptTemplate", version)

    private fun HttpResponse<String>.style(version: Int) = versioned("WritingStyle", version)

    private fun HttpResponse<String>.versioned(schema: String, version: Int): JsonNode = json(schema).also {
        assertEquals("\"$version\"" to version, headers().firstValue("ETag").orElse(null) to it["version"].asInt())
    }

    private fun HttpResponse<String>.json(schema: String): JsonNode {
        assertEquals(200, statusCode(), body())
        return Contracts.json.readTree(body()).valid(schema)
    }

    private fun JsonNode.valid(schema: String): JsonNode = also {
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), it), schema)
    }

    private fun JsonNode.names(field: String) = this[field].values().map { it.asString() }

    /** 이 채널의 템플릿과 말투 기록. 기록한 순서다. */
    private fun audits() = jdbc
        .sql(
            """
            SELECT action FROM audit_log
            WHERE channel_id = ? AND actor_id = ? AND (action LIKE 'PROMPT_%' OR action LIKE 'WRITING_%')
            ORDER BY created_at, id
            """,
        )
        .params(channel, owner.id).query(String::class.java).list().toList()
}
