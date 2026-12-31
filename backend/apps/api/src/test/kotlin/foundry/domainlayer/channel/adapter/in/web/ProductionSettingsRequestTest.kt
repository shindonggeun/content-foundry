package foundry.domainlayer.channel.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.TestSession
import foundry.support.assertError
import foundry.support.request
import foundry.support.settingsBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.databind.JsonNode
import java.util.UUID

/** 형식이 틀린 요청은 DB 를 읽기 전에 거절한다. H2 에는 테이블이 없어서, 조회까지 가면 500 이다. */
@ApiServerTest
class ProductionSettingsRequestTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    private lateinit var session: TestSession
    private val path = "/api/v1/channels/${UUID.randomUUID()}/production-settings"
    private val schema = Contracts.openApiSchema("ChannelProductionSettingsValues")

    @BeforeEach
    fun login() {
        session = store.addUser(passwords).openSession(port)
    }

    /** 기본값에서 적은 필드만 바꾼다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """{"voiceId":1,"captionPresetId":null,"discoveryTime":7,"defaultPublishTime":""} | /voiceId,/captionPresetId,/discoveryTime,/defaultPublishTime""",
            """{"targetDurationSeconds":"45","targetSceneCount":8.5,"dailyTopicCount":null} | /targetDurationSeconds,/targetSceneCount,/dailyTopicCount""",
            """{"targetDurationSeconds":29,"targetSceneCount":1,"dailyTopicCount":0} | /targetDurationSeconds,/targetSceneCount,/dailyTopicCount""",
            """{"targetDurationSeconds":61,"targetSceneCount":21,"dailyTopicCount":4} | /targetDurationSeconds,/targetSceneCount,/dailyTopicCount""",
            """{"voiceId":"Fake","captionPresetId":"a--b","discoveryTime":"7:00","defaultPublishTime":"24:00"} | /voiceId,/captionPresetId,/discoveryTime,/defaultPublishTime""",
            """{"discoveryTime":"07:00:00","defaultPublishTime":"07:60"} | /discoveryTime,/defaultPublishTime""",
            """{"defaultVideoTool":null} | /defaultVideoTool""",
            """{"defaultVideoTool":"INVALID"} | /defaultVideoTool""",
            """{"voiceSource":null} | /voiceSource""",
            """{"voiceSource":"NARRATION"} | /voiceSource""",
            """{"productionModePriority":null} | /productionModePriority""",
            """{"productionModePriority":"IMAGE_CENTRIC"} | /productionModePriority""",
            """{"productionModePriority":{"a":"IMAGE_CENTRIC"}} | /productionModePriority""",
            """{"productionModePriority":[]} | /productionModePriority""",
            """{"productionModePriority":["IMAGE_CENTRIC",null]} | /productionModePriority""",
            """{"productionModePriority":["MANUAL"]} | /productionModePriority""",
            """{"productionModePriority":["IMAGE_CENTRIC","IMAGE_CENTRIC"]} | /productionModePriority""",
            """{"zoneId":"Asia/Seoul","version":1} | /zoneId,/version""",
        ],
    )
    fun `wrong fields are named as in the contract`(changes: String, paths: String) =
        assertRefused(settingsBody(changes), paths.split(",").toSet())

    @Test
    fun `every field must be sent`() {
        val body = settingsBody()
        assertRefused(Contracts.json.createObjectNode(), body.propertyNames().map { "/$it" }.toSet())
        assertError(400, "VALIDATION_FAILED", put("[]"), "")
        assertError(400, "VALIDATION_FAILED", put("""{"voiceId":null,"voiceId":null}"""), "")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"defaultVideoTool":"GOOGLE_FLOW"}""",
            """{"voiceSource":"SCENE_VIDEO"}""",
            """{"voiceSource":"APP_SPEECH"}""",
            """{"voiceId":"a","targetDurationSeconds":30,"targetSceneCount":2,"discoveryTime":"00:00","defaultPublishTime":"23:59"}""",
            """{"targetDurationSeconds":60,"targetSceneCount":20,"dailyTopicCount":3,"productionModePriority":["AI_VIDEO_INCLUDED","IMAGE_CENTRIC"]}""",
        ],
    )
    fun `values on the edge pass the format check`(changes: String) {
        val body = settingsBody(changes)
        assertEquals(emptySet<String>(), Contracts.violations(schema, body))
        assertError(500, "INTERNAL_ERROR", put(body.toString()))
    }

    @Test
    fun `one strong etag is required`() {
        val values = listOf("1", "\"0\"", "\"01\"", "\"-1\"", "\"1234567890\"", "W/\"1\"", "*", "\"1\", \"2\"")
        (values.map { listOf(it) } + listOf(emptyList(), listOf("\"1\"", "\"2\""))).forEach { tags ->
            val headers = session.headers + tags.flatMap { listOf("If-Match", it) }
            val response = request(port, "PUT", path, *headers, body = settingsBody().toString())
            assertError(400, "VALIDATION_FAILED", response, "If-Match")
        }
    }

    @Test
    fun `session, csrf token and channel id are checked`() {
        listOf("GET", "PUT").forEach { method ->
            assertError(401, "AUTHENTICATION_REQUIRED", request(port, method, path))
            val badId = path.replace(Regex("[0-9a-f-]{36}"), "1-1-1-1-1")
            assertError(400, "VALIDATION_FAILED", request(port, method, badId, *session.headers, body = "{}"), "channelId")
        }
        assertError(403, "CSRF_TOKEN_INVALID", request(port, "PUT", path, "Cookie", session.cookie))
    }

    /** 서버와 계약이 같은 필드를 거절한다. */
    private fun assertRefused(body: JsonNode, paths: Set<String>) {
        assertEquals(paths, Contracts.violations(schema, body).map { "/" + it.split("/")[1] }.toSet())
        assertError(400, "VALIDATION_FAILED", put(body.toString()), *paths.toTypedArray())
    }

    private fun put(body: String) = request(port, "PUT", path, *session.headers, "If-Match", "\"1\"", body = body)
}
