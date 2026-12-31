package foundry.domainlayer.channel.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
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
import foundry.support.defaultSettings
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.request
import foundry.support.settingsBody
import foundry.support.whileFailing
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 채널별 제작 설정(ADR-039). DB 제약은 `PostgresMigrationTest` 가 본다. */
@PostgresApiTest
class ProductionSettingsPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val store: ProductionSettingsStore,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    private val changes = """
        {"voiceId":"fake-ko","captionPresetId":"test-outline","targetDurationSeconds":60,"targetSceneCount":10,
         "productionModePriority":["AI_VIDEO_INCLUDED","IMAGE_CENTRIC"],"discoveryTime":"07:00","dailyTopicCount":2,
         "defaultPublishTime":"18:30"}
    """

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
    }

    @Test
    fun `new channel answers the documented defaults`() {
        val settings = get().settings(version = 1)
        assertTrue(settings["usingDefaults"].asBoolean())
        assertEquals(listOf("$channel", "Asia/Seoul"), listOf("channelId", "zoneId").map { settings[it].asString() })
        assertEquals(settingsBody().put("defaultVideoTool", "MUSE").put("voiceSource", "SCENE_VIDEO"), settings["settings"])
        assertCommitted(versions = 1)

        val unchanged = request(port, "GET", path(channel), *session.headers, "If-None-Match", "\"1\"")
        assertEquals(304 to "", unchanged.statusCode() to unchanged.body())
    }

    @Test
    fun `legacy saves keep the channel video tool and disabled tools are refused`() {
        val saved = put(1, """{"defaultVideoTool":"GOOGLE_FLOW"}""").settings(version = 2)
        assertEquals("GOOGLE_FLOW", saved["settings"]["defaultVideoTool"].asString())
        put(2, changes).settings(version = 3)
        assertEquals("GOOGLE_FLOW", get().settings(version = 3)["settings"]["defaultVideoTool"].asString())
        for (tool in listOf("SELF_HOSTED", "OFFICIAL_API")) {
            val response = put(3, """{"defaultVideoTool":"$tool"}""")
            assertError(422, "UNPROCESSABLE_REQUEST", response, "/defaultVideoTool")
        }
        assertCommitted(versions = 3)
    }

    /** P3-34. 이전 화면은 음성 방식을 보내지 않는다. 고른 적이 없으면 음색을 따르고, 고른 뒤에는 그 방식을 유지한다. */
    @Test
    fun `saves without a voice source keep the chosen one`() {
        assertEquals("APP_SPEECH", put(1, changes).settings(version = 2).voiceSource())
        assertEquals(null to null, chosen(2) to chosen(1))

        assertEquals("SCENE_VIDEO", put(2, """{"voiceId":"fake-ko","voiceSource":"SCENE_VIDEO"}""").settings(version = 3).voiceSource())
        assertEquals("SCENE_VIDEO", put(3, """{"voiceId":"fake-ko","dailyTopicCount":2}""").settings(version = 4).voiceSource())
        assertEquals("SCENE_VIDEO" to "SCENE_VIDEO", get().settings(version = 4).voiceSource() to chosen(4))
        // 음색은 나중에 고를 수 있다. 음색 없는 앱 음성은 승인에서 막는다
        assertEquals("APP_SPEECH", put(4, """{"voiceSource":"APP_SPEECH"}""").settings(version = 5).voiceSource())
        assertCommitted(versions = 5)
    }

    /** P3-34. 지금 쓰는 방식과 같아도 보내면 고른 것이라, 음색을 골라도 바뀌지 않는다. */
    @Test
    fun `sending the voice source in use chooses it`() {
        assertFalse(get().settings(version = 1)["voiceSourceChosen"].asBoolean())
        val sent = """{"voiceSource":"SCENE_VIDEO"}"""
        assertTrue(put(1, sent).settings(version = 2)["voiceSourceChosen"].asBoolean())
        put(2, sent).settings(version = 2)
        assertEquals("SCENE_VIDEO", put(2, """{"voiceId":"fake-ko"}""").settings(version = 3).voiceSource())
        assertCommitted(versions = 3)
    }

    /** 제작이 적어 둔 이전 버전은 설정을 바꿔도 그대로 읽힌다. */
    @Test
    fun `saving adds a version and keeps the earlier one`() {
        val saved = put(1, changes).settings(version = 2)
        assertFalse(saved["usingDefaults"].asBoolean())
        assertEquals(settingsBody(changes).put("defaultVideoTool", "MUSE").put("voiceSource", "APP_SPEECH"), saved["settings"])
        assertEquals(saved, get().settings(version = 2))
        assertCommitted(versions = 2)

        val earlier = store.find(channel, 1)
        assertEquals(defaultSettings to true, earlier?.values to earlier?.usingDefaults)
        assertEquals(null, store.find(channel, 3))
    }

    @Test
    fun `stale saves conflict and unchanged saves write nothing`() {
        put(1, changes).settings(version = 2)
        listOf(1, 3).forEach { assertError(409, "VERSION_CONFLICT", put(it, "{}")) }
        put(2, changes).settings(version = 2)
        assertCommitted(versions = 2)
    }

    @Test
    fun `one of two concurrent saves wins`() {
        val responses = concurrently(2) { put(1, """{"targetSceneCount":${5 + it}}""") }
        assertEquals(listOf(200, 409), responses.map { it.statusCode() }.sorted())
        assertError(409, "VERSION_CONFLICT", responses.single { it.statusCode() == 409 })
        assertEquals(responses.single { it.statusCode() == 200 }.settings(version = 2), get().settings(version = 2))
        assertCommitted(versions = 2)
    }

    /** 순서를 고정한다: 같은 버전을 쓰는 중인 다른 트랜잭션이 끝나기를 기다렸다가 그 결과를 따른다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `save waits for the transaction that writes the same version`(commits: Boolean) {
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().use {
                it.executeUpdate("INSERT INTO channel_production_settings (channel_id, version) VALUES ('$channel', 2)")
            }
            val response = CompletableFuture.supplyAsync { put(1, changes) }
            await().atMost(Duration.ofSeconds(20)).until { holder.blocksAnother() }
            assertFalse(response.isDone)

            if (commits) holder.commit() else holder.rollback()
            val result = response.get(20, TimeUnit.SECONDS)
            if (commits) assertError(409, "VERSION_CONFLICT", result) else result.settings(version = 2)
        }
        assertCommitted(versions = 2, saves = if (commits) 0 else 1)
    }

    @Test
    fun `unregistered ids and impossible scene counts are refused`() {
        val refused = put(1, """{"voiceId":"unknown","captionPresetId":"unknown","targetSceneCount":2}""")
        assertError(422, "UNPROCESSABLE_REQUEST", refused, "/voiceId", "/captionPresetId", "/targetSceneCount")
        assertCommitted(versions = 1)
    }

    @Test
    fun `members read and only the owner changes`() {
        listOf("VIEWER", "EDITOR", "REVIEWER").forEach { role ->
            val member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
            get(member).settings(version = 1)
            assertError(403, "CHANNEL_ACCESS_DENIED", put(1, changes, member))
        }
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val refused = listOf(channel, UUID.randomUUID()).flatMap { listOf(get(stranger, it), put(1, changes, stranger, it)) }
        refused.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)
        assertCommitted(versions = 1)
    }

    @Test
    fun `failed audit record leaves no version`() {
        val mine = "NEW.actor_id = '${owner.id}' AND NEW.action = 'PRODUCTION_SETTINGS_CHANGED'"
        jdbc.whileFailing("INSERT", "audit_log", mine) { assertError(500, "INTERNAL_ERROR", put(1, changes)) }
        assertCommitted(versions = 1)
        put(1, changes).settings(version = 2)
    }

    private fun JsonNode.voiceSource() = this["settings"]["voiceSource"].asString()

    private fun chosen(version: Int) = store.find(channel, version)?.values?.chosenVoiceSource?.name

    private fun path(channel: UUID) = "/api/v1/channels/$channel/production-settings"

    private fun get(session: TestSession = this.session, channel: UUID = this.channel) =
        request(port, "GET", path(channel), *session.headers)

    private fun put(version: Int, changes: String, session: TestSession = this.session, channel: UUID = this.channel) =
        request(
            port, "PUT", path(channel), *session.headers, "If-Match", "\"$version\"",
            body = settingsBody(changes).toString(),
        )

    /** 200 이고 계약에 맞으며 본문과 ETag 가 [version] 이다. */
    private fun HttpResponse<String>.settings(version: Int): JsonNode {
        assertEquals(200, statusCode(), body())
        val settings = Contracts.json.readTree(body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ProductionSettings"), settings))
        assertEquals("\"$version\"" to version, headers().firstValue("ETag").orElse(null) to settings["version"].asInt())
        return settings
    }

    /** API 로 저장한 만큼만 감사 기록이 있다. */
    private fun assertCommitted(versions: Int, saves: Int = versions - 1) {
        assertEquals(versions, jdbc.count("channel_production_settings WHERE channel_id = ?", channel))
        assertEquals(
            saves,
            jdbc.count(
                "audit_log WHERE channel_id = ? AND entity_id = ? AND actor_id = ? AND action = 'PRODUCTION_SETTINGS_CHANGED'",
                channel, channel, owner.id,
            ),
        )
    }
}
