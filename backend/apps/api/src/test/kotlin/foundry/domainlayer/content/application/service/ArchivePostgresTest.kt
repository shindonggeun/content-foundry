package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ContentState
import foundry.support.AssetClient
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestAccount
import foundry.support.TestFile
import foundry.support.TestSession
import foundry.support.addAsset
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.createConversation
import foundry.support.createTopic
import foundry.support.decideScript
import foundry.support.defaultSettings
import foundry.support.editContent
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.randomKey
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.setContentState
import foundry.support.startDiscovery
import foundry.support.toBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.net.http.HttpResponse
import java.time.LocalTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.UUID

@PostgresApiTest
class ArchivePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
) {
    private val owner = jdbc.addUser(passwords, admin = true)
    private val session = owner.openSession(port)
    private val channel = newChannel(port, session)
    private val channelPath = "/api/v1/channels/$channel"

    private fun content(title: String): UUID {
        val topic = createTopic(port, session, channel, title = title).json("Topic", 201)
        return newContent(port, session, UUID.fromString(topic["topicId"].asString()))
    }

    private fun get(path: String) = request(port, "GET", path, *session.headers)

    private fun channels(query: String = "") =
        get("/api/v1/channels$query").json("ChannelPage")["items"].values().map { it["channelId"].asString() }

    private fun contents(query: String = "") =
        get("$channelPath/contents$query").json("ContentPage")["items"].values().map { it["contentId"].asString() }

    private fun change(path: String, method: String, actor: TestSession = session) =
        request(port, method, "$path/archive", *actor.headers)

    private fun twice(path: String, method: String, actor: TestSession = session) {
        repeat(2) {
            val response = change(path, method, actor)
            assertEquals(204, response.statusCode(), response.body())
            assertEquals("", response.body())
        }
    }

    private fun blocked(response: HttpResponse<String>) {
        assertEquals(409, response.statusCode(), response.body())
        assertEquals("CONTENT_STATE_CONFLICT", Contracts.json.readTree(response.body())["code"].asString())
    }

    @Test
    fun `both directions require csrf and the right role even when already in the requested state`() {
        val path = "/api/v1/contents/${content("권한")}"
        fun member(role: String) = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
        val editor = member("EDITOR")
        val viewer = member("VIEWER")
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        newChannel(port, stranger)
        for (method in listOf("PUT", "DELETE")) {
            if (method == "DELETE") twice(channelPath, method)
            twice(path, method, editor)
            if (method == "PUT") twice(channelPath, method)
            for (resource in listOf(path, channelPath)) {
                val missing = request(port, method, "$resource/archive", "Cookie", session.cookie)
                assertError(403, "CSRF_TOKEN_INVALID", missing)
                assertError(404, "RESOURCE_NOT_FOUND", change(resource, method, stranger))
                assertError(403, "CHANNEL_ACCESS_DENIED", change(resource, method, viewer))
            }
            assertError(403, "CHANNEL_ACCESS_DENIED", change(channelPath, method, editor))
        }
    }

    @Test
    fun `search uses literal substrings of topic and current script within the chosen archive`() {
        val id = content("앞 AbC%_ 뒤")
        val other = content("abcXYZ")
        val path = "/api/v1/contents/$id"
        editContent(port, session, id, sampleDraft.copy(title = "첫 ScriptTitle").toBody()).json("Content")
        assertEquals(listOf("$id"), contents("?q=aBc%25_"))
        assertEquals(listOf("$id"), contents("?q=sCRipt"))
        twice(path, "PUT")
        assertEquals(listOf("$other"), contents())
        assertEquals(contents(), contents("?archived=false"))
        assertEquals(emptyList<String>(), contents("?q=script"))
        assertEquals(listOf("$id"), contents("?archived=true&q=SCRIPT"))
        assertEquals(listOf("$id"), contents("?archived=true&q=abc%25_"))
        twice(path, "DELETE")
        assertEquals(emptyList<String>(), contents("?archived=true"))
        assertEquals(listOf("$id"), contents("?q=script"))
    }

    @Test
    fun `channel archive hides the channel but preserves assets and independently archived content`() {
        val id = content("기록 보존")
        val path = "/api/v1/contents/$id"
        val asset = jdbc.addAsset(channel)
        val file = get("/api/v1/assets/$asset").json("Asset")
        twice(path, "PUT")
        twice(channelPath, "PUT")
        assertEquals(emptyList<String>(), channels())
        assertEquals(channels(), channels("?archived=false"))
        assertEquals(listOf("$channel"), channels("?archived=true"))
        assertEquals(file, get("/api/v1/assets/$asset").json("Asset"))
        blocked(startDiscovery(port, session, channel))
        blocked(createConversation(port, session, channel))
        twice(channelPath, "DELETE")
        assertEquals(listOf("$channel"), channels())
        assertEquals(emptyList<String>(), channels("?archived=true"))
        assertEquals(listOf("$id"), contents("?archived=true"))
        assertEquals(file, get("/api/v1/assets/$asset").json("Asset"))
        assertEquals(201, createConversation(port, session, channel).statusCode())
    }

    @Test
    fun `archived content remains readable and cannot start a conversation or an approval`() {
        val id = content("검수")
        val path = "/api/v1/contents/$id"
        editContent(port, session, id, sampleDraft.toBody()).json("Content")
        jdbc.setContentState(id, ContentState.AWAITING_SCRIPT_REVIEW)
        val revision = get("$path/revisions/1").json("Revision")
        val revisionId = revision["revisionId"].asString()
        val hash = revision["scriptSubjectHash"].asString()
        val body = """{"decision":"APPROVE","subjectVersion":1,"subjectHash":"$hash"}"""
        // 음성을 얻을 길이 없는 설정이어도(P3-35) 보관한 대상에는 409 가 먼저다
        val settings = beans.getBean(ProductionSettingsStore::class.java)
        settings.insert(channel, 2, defaultSettings.copy(chosenVoiceSource = VoiceSource.APP_SPEECH), owner.id)
        for (resource in listOf(path, channelPath)) {
            twice(resource, "PUT")
            get(path).json("Content")
            assertEquals(revision, get("$path/revisions/1").json("Revision"))
            blocked(createConversation(port, session, channel, contentId = id))
            blocked(decideScript(port, session, revisionId, body))
            twice(resource, "DELETE")
        }
        assertError(422, "UNPROCESSABLE_REQUEST", decideScript(port, session, revisionId, body), "revisionId")
        settings.insert(channel, 3, defaultSettings.copy(chosenVoiceSource = VoiceSource.SCENE_VIDEO), owner.id)
        decideScript(port, session, revisionId, body).json("Approval", 201)
    }

    @Test
    fun `archive waits for a concurrent job and checks the committed status`() {
        val script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = true), channel)
        val revision = script.edit()
        val approval = script.decide(revision)
        val pending = beans.getBean(TransactionTemplate::class.java).execute {
            script.start(revision, approval)
            val result = CompletableFuture.supplyAsync { change("/api/v1/contents/${script.content}", "PUT") }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (jdbc.count("pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid))") == 0) {
                check(!result.isDone && System.nanoTime() < deadline)
                Thread.sleep(20)
            }
            result
        }
        blocked(checkNotNull(pending).get(20, TimeUnit.SECONDS))
    }

    @Test
    fun `a pending upload blocks channel archive and scheduling follows restoration`() {
        val settings = beans.getBean(ProductionSettingsStore::class.java)
        settings.insert(channel, 2, defaultSettings.copy(discoveryTime = LocalTime.NOON), owner.id)
        fun scheduled() = settings.findWithDiscoveryTime().any { it.channelId == channel }
        assertEquals(true, scheduled())
        val asset = jdbc.addAsset(channel, status = "PENDING")
        blocked(change(channelPath, "PUT"))
        jdbc.sql("UPDATE assets SET created_at = now() - interval '1 day', expires_at = now() - interval '1 second' WHERE id = ?").param(asset).update()
        twice(channelPath, "PUT")
        assertEquals(false, scheduled())
        twice(channelPath, "DELETE")
        assertEquals(true, scheduled())
    }

    @Test
    fun `active job and then unknown provider result independently block both archives`() {
        val script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = true), channel)
        val revision = script.edit()
        val approval = script.decide(revision)
        val job = script.start(revision, approval)
        val path = "/api/v1/contents/${script.content}"
        fun checkBlocked() {
            blocked(change(path, "PUT"))
            blocked(change(channelPath, "PUT"))
            assertEquals(listOf("$channel"), channels())
            assertEquals(listOf("${script.content}"), contents())
        }
        checkBlocked()
        request(port, "POST", "/api/v1/jobs/${job.id}/cancel", *session.headers, "Idempotency-Key", randomKey())
            .json("JobAccepted", 202)

        // 종료한 작업에 아직 대조하지 못한 공급사 요청만 남긴다. 실제 제출은 없다.
        val account = TestAccount(jdbc)
        val requestId = UUID.randomUUID()
        val inserted = jdbc.sql(
            """
            INSERT INTO provider_requests
                (id, request_key, job_id, account_id, price_version_id, model, capability, unit, estimated_max,
                 input_hash, state, submit_started_at, created_at)
            SELECT ?, ?, ?, ?, id, model, capability, unit, 1, repeat('0', 64), 'UNKNOWN', now(), now()
            FROM provider_price_versions WHERE model = ?
            """,
        ).params(requestId, "${job.id}:1", job.id, account.id, account.model).update()
        assertEquals(1, inserted)
        try {
            checkBlocked()
        } finally {
            jdbc.sql("UPDATE provider_requests SET state = 'RELEASED', actual = 0, closed_at = now() WHERE id = ?")
                .param(requestId).update()
        }
        val history = "/api/v1/revisions/${revision.id}/script-approvals"
        for (resource in listOf(path, channelPath)) {
            twice(resource, "PUT")
            twice(resource, "DELETE")
            val decisions = get(history).json("ScriptApprovalHistory")
            assertEquals("$approval", decisions["effectiveApprovalId"].asString())
            assertEquals(1, jdbc.count("provider_requests WHERE id = ? AND state = 'RELEASED'", requestId))
        }
    }
}


// 접수만 시험한다. 파일을 전송하거나 외부 저장소에 연결하지 않는다.
@PostgresApiTest
class ArchiveUploadPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("STORAGE_ENDPOINT") { "http://127.0.0.1:1" }
            registry.add("STORAGE_BUCKET") { "test-archive" }
            registry.add("STORAGE_ACCESS_KEY") { "test" }
            registry.add("STORAGE_SECRET_KEY") { "test" }
        }
    }

    @Test
    fun `archive rejects new upload reservations but allows replay`() {
        val session = jdbc.addUser(passwords, admin = true).openSession(port)
        val channel = newChannel(port, session)
        val client = AssetClient(port, session)
        val file = TestFile.png()
        val key = randomKey()
        val created = client.create(channel, file, key)
        assertEquals(201, created.statusCode(), created.body())
        jdbc.sql(
            "UPDATE assets SET created_at = now() - interval '1 day', expires_at = now() - interval '1 second' WHERE channel_id = ?",
        ).param(channel).update()
        assertEquals(204, request(port, "PUT", "/api/v1/channels/$channel/archive", *session.headers).statusCode())
        assertError(409, "CONTENT_STATE_CONFLICT", client.create(channel, file))
        assertEquals(created.body(), client.create(channel, file, key).body())
    }
}
