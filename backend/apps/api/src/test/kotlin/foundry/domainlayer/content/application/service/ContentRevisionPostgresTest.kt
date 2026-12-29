package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSource
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.contentHash
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.whileFailing
import foundry.support.withScene
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** revision 저장. 서비스를 직접 부르고 결과는 API 로 읽는다. 편집 API 는 [ContentEditPostgresTest] 가 본다. */
@PostgresApiTest
class ContentRevisionPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val contents: ContentService,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions)
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var topic: UUID
    private lateinit var content: UUID
    private lateinit var source: RevisionSource
    private val changed = sampleDraft.withScene(1) { copy(durationMs = 7001) }

    @BeforeEach
    fun createContent() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        topic = newTopic(port, session, channel)
        content = newContent(port, session, topic)
        source = jdbc.answerOf(port, session, channel)
    }

    @Test
    fun `saved revision is read back as it was written`() {
        save()
        val response = get("/api/v1/contents/$content")
        val detail = response.json("Content")
        assertEquals("\"2\"", response.headers().firstValue("ETag").orElseThrow())
        assertEquals(304, get("/api/v1/contents/$content", headers = arrayOf("If-None-Match", "\"2\"")).statusCode())
        assertEquals(listOf(2, 1), listOf(detail["version"], detail.at("/currentRevision/revisionNo")).map { it.asInt() })
        assertEquals("DRAFT", detail["state"].asString())

        val revision = revision(1)
        val summary = detail["currentRevision"]
        summary.propertyNames().forEach { assertEquals(summary[it], revision[it], it) }
        assertEquals("$content", revision["contentId"].asString())
        assertEquals(contentHash(sampleDraft), revision["contentHash"].asString())
        assertEquals(sampleDraft, revision.toDraft())
        assertEquals(listOf(1, 2), revision["scenes"].values().map { it["seq"].asInt() })

        val audit = "audit_log WHERE action = 'CONTENT_REVISION_CREATED' AND entity_type = 'CONTENT_REVISION' " +
            "AND entity_id = CAST(? AS uuid) AND actor_id = ? AND channel_id = ?"
        assertEquals(1, jdbc.count(audit, revision["revisionId"].asString(), owner.id, channel))
        assertSaved(1)
    }

    @Test
    fun `earlier revisions stay as they were`() {
        save()
        val first = revision(1)
        val updated = save(changed, expectedVersion = 2)
        assertEquals(listOf(3, 2), listOf(updated.version, updated.currentRevision?.revisionNo))
        assertEquals(first, revision(1))
        assertEquals(changed, revision(2).toDraft())
        assertNotEquals(first["contentHash"], revision(2)["contentHash"])
        assertEquals(404, get("/api/v1/contents/$content/revisions/3").statusCode())
        assertSaved(2)
    }

    /** revision 이 실제로 있어야 권한 때문에 404 인지 알 수 있다. */
    @Test
    fun `revision of another channel looks like a missing one`() {
        save()
        val outsider = jdbc.addUser(passwords, admin = true).openSession(port)
        val responses = listOf(content, UUID.randomUUID()).flatMap {
            listOf("/api/v1/contents/$it", "/api/v1/contents/$it/revisions/1").map { path -> get(path, outsider) }
        }
        responses.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, responses.map(::errorWithoutTraceId).toSet().size)

        val viewer = jdbc.addUser(passwords)
        jdbc.addMember(channel, viewer, "VIEWER")
        val response = get("/api/v1/contents/$content/revisions/1", viewer.openSession(port))
        assertEquals(sampleDraft, response.json("Revision").toDraft())
    }

    @Test
    fun `equal content has an equal hash and is not saved twice`() {
        val first = save()
        val again = save(expectedVersion = 2)
        assertEquals(listOf(first.version, first.currentRevision?.id), listOf(again.version, again.currentRevision?.id))
        assertSaved(1)
        // 내용이 같아도 기대 버전을 먼저 본다
        assertThrows(VersionConflictException::class.java) { save(expectedVersion = 1) }

        val sibling = newContent(port, session, topic)
        assertEquals(first.currentRevision?.contentHash, save(content = sibling).currentRevision?.contentHash)
        // 앞의 내용으로 돌아가는 것은 새 revision 이다
        save(changed, expectedVersion = 2)
        assertEquals(3, save(expectedVersion = 3).currentRevision?.revisionNo)
    }

    @Test
    fun `largest revision fits`() {
        val scene = sampleDraft.scenes[0].copy(
            durationMs = 60_000, narration = "😀".repeat(1000), caption = "가".repeat(500),
            imagePrompt = "가".repeat(2000), videoPrompt = "가".repeat(2000),
        )
        val largest = RevisionDraft("😀".repeat(100), List(60) { scene })
        save(largest)
        assertEquals(largest, revision(1).toDraft())
    }

    /**
     * 앞의 저장이 커밋되기 전에 두 번째 저장을 시작한다. 기다린 뒤에는 앞의 결과를 보고 판단해야 한다.
     * 기대 버전 1 은 이미 지난 값이고, 2 는 앞의 저장이 만든 값이다.
     */
    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `second save waits for the first and sees its result`(expectedVersion: Int) {
        lateinit var second: CompletableFuture<Content>
        transaction.executeWithoutResult {
            addRevision(sampleDraft)
            second = CompletableFuture.supplyAsync { save(changed, expectedVersion) }
            // 같은 스레드여야 이 트랜잭션의 연결로 묻는다
            await().pollInSameThread().atMost(Duration.ofSeconds(8)).until {
                jdbc.count("pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid))") > 0
            }
        }
        val result = runCatching { second.get(20, TimeUnit.SECONDS) }
        if (expectedVersion == 1) {
            assertInstanceOf(VersionConflictException::class.java, result.exceptionOrNull()?.cause)
            assertSaved(1)
        } else {
            val updated = result.getOrThrow()
            assertEquals(listOf(3, 2), listOf(updated.version, updated.currentRevision?.revisionNo))
            assertSaved(2)
        }
    }

    @Test
    fun `refused save leaves nothing`() {
        assertThrows(VersionConflictException::class.java) { save(expectedVersion = 2) }
        val invalid = assertThrows(UnprocessableRequestException::class.java) {
            save(sampleDraft.withScene(1) { copy(caption = " ") })
        }
        assertEquals(setOf("scenes/1/caption"), invalid.reasons.keys)
        assertThrows(ResourceNotFoundException::class.java) { save(content = UUID.randomUUID()) }
        assertThrows(ResourceNotFoundException::class.java) { save(channel = newChannel(port, session)) }
        // 부르는 쪽의 트랜잭션 없이는 실행되지 않는다
        assertThrows(IllegalTransactionStateException::class.java) { addRevision(sampleDraft) }
        assertSaved(0)
    }

    @ParameterizedTest
    @ValueSource(strings = ["content_revisions", "scenes", "contents", "audit_log"])
    fun `failure of any write leaves nothing`(table: String) {
        val event = if (table == "contents") "UPDATE" else "INSERT"
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertThrows(DataAccessException::class.java) { save() }
        }
        assertSaved(0)
        save()
        assertSaved(1)
    }

    @Test
    fun `new revision sends a reviewed content back to the script`() {
        save()
        setState(ContentState.APPROVED)
        // 내용이 같으면 상태도 그대로다
        assertEquals(ContentState.APPROVED, save(expectedVersion = 2).state)
        assertEquals(ContentState.SCRIPT_READY, save(changed, expectedVersion = 2).state)
        assertSaved(2, state = ContentState.SCRIPT_READY)

        setState(ContentState.PUBLISHED)
        assertThrows(ContentStateConflictException::class.java) { save(expectedVersion = 3) }
        assertSaved(2, state = ContentState.PUBLISHED)
    }

    /** 제목과 다른 장면은 저장된 글자 그대로 옮기고, 답변에 없는 프롬프트는 이어받지 않는다. */
    @Test
    fun `one scene is replaced and the rest stay`() {
        save()
        val scene = SceneDraft(durationMs = 1, narration = "새 말", caption = "새 자막")
        val updated = replace(sceneId(1, seq = 2), scene, expectedVersion = 2)
        assertEquals(listOf(3, 2), listOf(updated.version, updated.currentRevision?.revisionNo))
        assertEquals(sampleDraft.withScene(1) { scene }, revision(2).toDraft())
        // 같은 내용이면 저장하지 않는다
        assertEquals(3, replace(sceneId(2, seq = 2), scene, expectedVersion = 3).version)
        assertSaved(2)
    }

    @Test
    fun `scene that is not in the current revision is refused`() {
        val scene = sampleDraft.scenes[0].copy(caption = "새 자막")
        fun assertRefused(expected: String, sceneId: UUID, version: Int, changed: SceneDraft = scene) {
            val refused = assertThrows(UnprocessableRequestException::class.java) { replace(sceneId, changed, version) }
            assertEquals(setOf(expected), refused.reasons.keys)
        }
        assertRefused("sceneId", UUID.randomUUID(), version = 1)
        save()
        val old = sceneId(1, seq = 1)
        save(changed, expectedVersion = 2)
        // 버전만 새로 받고 지난 revision 의 장면을 고른 요청이다. 자리가 같아도 바꾸지 않는다
        assertRefused("sceneId", old, version = 3)
        assertRefused("caption", sceneId(2, seq = 1), version = 3, scene.copy(caption = " "))
        assertThrows(VersionConflictException::class.java) { replace(old, scene, expectedVersion = 2) }
        assertThrows(IllegalTransactionStateException::class.java) { replaceScene(old, scene, expectedVersion = 3) }
        // 권한은 부르는 쪽이 보지만, 그 사이 멤버가 아니게 됐으면 장면이 틀렸다고 답하지 않는다
        val outsider = jdbc.addUser(passwords).id
        assertThrows(ResourceNotFoundException::class.java) { replace(sceneId(2, seq = 1), scene, 3, outsider) }
        assertSaved(2)
    }

    @Test
    fun `scenes replaced at once are saved once`() {
        save()
        val scenes = listOf(1, 2).map { sceneId(1, seq = it) }
        val results = concurrently(2) { runCatching { replace(scenes[it], SceneDraft(1, "말 $it", "자막"), expectedVersion = 2) } }
        assertInstanceOf(VersionConflictException::class.java, results.single { it.isFailure }.exceptionOrNull())
        assertSaved(2)
    }

    private fun replace(sceneId: UUID, scene: SceneDraft, expectedVersion: Int, actorId: UUID = owner.id): Content =
        transaction.execute { replaceScene(sceneId, scene, expectedVersion, actorId) }!!

    private fun replaceScene(sceneId: UUID, scene: SceneDraft, expectedVersion: Int, actorId: UUID = owner.id) =
        contents.replaceScene(channel, content, expectedVersion, sceneId, scene, actorId, traceId = "trace", source)

    private fun sceneId(revisionNo: Int, seq: Int): UUID =
        UUID.fromString(revision(revisionNo)["scenes"][seq - 1]["sceneId"].asString())

    private fun save(
        draft: RevisionDraft = sampleDraft,
        expectedVersion: Int = 1,
        content: UUID = this.content,
        channel: UUID = this.channel,
    ): Content = transaction.execute { addRevision(draft, expectedVersion, content, channel) }!!

    private fun addRevision(
        draft: RevisionDraft,
        expectedVersion: Int = 1,
        content: UUID = this.content,
        channel: UUID = this.channel,
    ) = contents.addRevision(channel, content, expectedVersion, draft, owner.id, traceId = "trace")

    private fun setState(state: ContentState) {
        jdbc.sql("UPDATE contents SET state = ? WHERE id = ?").params(state.name, content).update()
    }

    private fun get(path: String, session: TestSession = this.session, vararg headers: String) =
        request(port, "GET", path, *session.headers, *headers)

    private fun HttpResponse<String>.json(schema: String): JsonNode {
        assertEquals(200, statusCode(), body())
        val body = Contracts.json.readTree(body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), body))
        return body
    }

    private fun revision(no: Int): JsonNode = get("/api/v1/contents/$content/revisions/$no").json("Revision")

    /** 읽은 revision 의 내용만 저장할 때의 모양으로 되돌린다. */
    private fun JsonNode.toDraft() = RevisionDraft(
        this["title"].asString(),
        this["scenes"].values().map { scene ->
            fun textOrNull(name: String) = scene[name].takeUnless { it.isNull }?.asString()
            SceneDraft(
                scene["durationMs"].asInt(), scene["narration"].asString(), scene["caption"].asString(),
                textOrNull("imagePrompt"), textOrNull("videoPrompt"),
            )
        },
    )

    /** 이 콘텐츠에 커밋된 revision 의 수와, 거기서 정해지는 나머지 값. */
    private fun assertSaved(revisions: Int, state: ContentState = ContentState.DRAFT) {
        assertEquals(revisions, jdbc.count("content_revisions WHERE content_id = ?", content))
        val audits = "audit_log a JOIN content_revisions r ON r.id = a.entity_id WHERE r.content_id = ?"
        assertEquals(revisions, jdbc.count(audits, content))
        val detail = get("/api/v1/contents/$content").json("Content")
        assertEquals(revisions + 1, detail["version"].asInt())
        assertEquals(revisions, detail["currentRevision"].let { if (it.isNull) 0 else it["revisionNo"].asInt() })
        assertEquals(state.name, detail["state"].asString())
    }
}
