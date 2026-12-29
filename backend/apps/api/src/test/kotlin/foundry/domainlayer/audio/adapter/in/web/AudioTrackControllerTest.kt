package foundry.domainlayer.audio.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.TestSession
import foundry.support.assertError
import foundry.support.randomKey
import foundry.support.request
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/** 형식이 틀린 요청. H2 에는 테이블이 없어서, DB 까지 가면 500 이다. */
@ApiServerTest
class AudioTrackControllerTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    private lateinit var admin: TestSession
    private val tracks = "/api/v1/channels/${UUID.randomUUID()}/audio-tracks"
    private val rights = "/api/v1/audio-tracks/${UUID.randomUUID()}/rights"

    @BeforeEach
    fun login() {
        admin = store.addUser(passwords).openSession(port)
    }

    /** 정상 본문에서 적은 필드만 바꾼다. 첫 줄은 빈 본문이다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/assetId,/kind,/title'""",
            """'{"assetId":"1-1-1-1-1","kind":"VOICE","title":" ","x":1}' | '/assetId,/kind,/title,/x'""",
            """'{"assetId":null,"kind":null,"title":null}' | '/assetId,/kind,/title'""",
            """'{"title":"a\nb","mood":"Calm","effectPurpose":"INTRO"}' | '/title,/mood,/effectPurpose'""",
            """'{"mood":"","bpm":19,"loudnessLufs":-71}' | '/mood,/bpm,/loudnessLufs'""",
            """'{"mood":"calm-","bpm":301,"loudnessLufs":1}' | '/mood,/bpm,/loudnessLufs'""",
            """'{"bpm":90.5,"loudnessLufs":-17.0}' | '/bpm,/loudnessLufs'""",
            """'{"bpm":null,"loudnessLufs":"-17"}' | '/bpm,/loudnessLufs'""",
        ],
    )
    fun `malformed track fields are named`(fields: String, paths: String) {
        val valid = """{"assetId":"${UUID.randomUUID()}","kind":"MUSIC","title":"음악","mood":"calm","loudnessLufs":-17}"""
        assertError(400, "VALIDATION_FAILED", post(tracks, change(valid, fields)), *paths.split(",").toTypedArray())
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/decision'""",
            """'{"decision":"REVIEW_REQUIRED","expired":false}' | '/decision,/expired'""",
            """'{"licenseName":"a\nb","source":"","attributionText":"\u3000"}' | '/licenseName,/source,/attributionText'""",
            """'{"evidenceAssetId":"1-1-1-1-1","note":"a\u0000"}' | '/evidenceAssetId,/note'""",
            """'{"expiresAt":"2027-01-01"}' | '/expiresAt'""",
            """'{"expiresAt":"2027-01-01T09:00:00+09:00"}' | '/expiresAt'""",
            """'{"expiresAt":"2027-01-01T24:00:00Z"}' | '/expiresAt'""",
            // 모양은 맞지만 달력에 없다
            """'{"expiresAt":"2027-02-29T00:00:00Z"}' | '/expiresAt'""",
        ],
    )
    fun `malformed rights fields are named`(fields: String, paths: String) {
        val valid = """{"decision":"CLEARED","licenseName":"CC0","source":"직접 녹음","evidenceAssetId":"${UUID.randomUUID()}"}"""
        assertError(400, "VALIDATION_FAILED", post(rights, change(valid, fields)), *paths.split(",").toTypedArray())
    }

    @Test
    fun `text has a limit`() {
        val track = """{"title":"${"가".repeat(101)}","mood":"${"a".repeat(33)}"}"""
        assertError(400, "VALIDATION_FAILED", post(tracks, track), "/assetId", "/kind", "/title", "/mood")
        val long = mapOf("licenseName" to 100, "source" to 500, "attributionText" to 300, "note" to 500)
            .mapValues { (_, limit) -> "가".repeat(limit + 1) }
        val response = post(rights, Contracts.json.writeValueAsString(long + ("decision" to "CLEARED")))
        assertError(400, "VALIDATION_FAILED", response, *long.keys.map { "/$it" }.toTypedArray())
    }

    @ParameterizedTest
    @ValueSource(strings = ["not-a-uuid", "1-1-1-1-1", "00000000-0000-4000-8000-00000000000A"])
    fun `path ids are lower case uuids`(id: String) {
        assertError(400, "VALIDATION_FAILED", get("/api/v1/audio-tracks/$id"), "trackId")
        assertError(400, "VALIDATION_FAILED", post("/api/v1/audio-tracks/$id/rights", "{}"), "trackId")
        assertError(400, "VALIDATION_FAILED", get("/api/v1/channels/$id/audio-tracks"), "channelId")
        assertError(400, "VALIDATION_FAILED", post("/api/v1/channels/$id/audio-tracks", "{}"), "channelId")
    }

    @Test
    fun `every new post needs an idempotency key`() = listOf(tracks, rights).forEach {
        assertError(400, "VALIDATION_FAILED", request(port, "POST", it, *admin.headers, body = "{}"), "Idempotency-Key")
    }

    @ParameterizedTest
    @CsvSource(
        "kind=, kind",
        "kind=music, kind",
        "kind=MUSIC&kind=EFFECT, kind",
        "limit=101, limit",
        "cursor=, cursor",
        "cursor=1_1-1-1-1-1, cursor",
        "cursor=1234567890123456789_00000000-0000-4000-8000-000000000001, cursor",
        "cursor=1_------------------------------------, cursor",
    )
    fun `list parameters are checked`(query: String, path: String) =
        assertError(400, "VALIDATION_FAILED", get("$tracks?$query"), path)

    private fun get(path: String) = request(port, "GET", path, *admin.headers)

    private fun post(path: String, body: String) =
        request(port, "POST", path, *admin.headers, "Idempotency-Key", randomKey(), body = body)

    private fun change(valid: String, fields: String): String {
        val changes = Contracts.json.readTree(fields) as ObjectNode
        val body = if (changes.isEmpty) changes else (Contracts.json.readTree(valid) as ObjectNode).setAll(changes)
        return Contracts.json.writeValueAsString(body)
    }
}
