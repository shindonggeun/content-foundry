package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.adapter.out.persistence.FIND_SCENE_VIDEOS_SQL
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.domain.model.ContentState
import foundry.support.AssetClient
import foundry.support.ReviewedScript
import foundry.support.StorageApiTest
import foundry.support.TestFile
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.asset
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.setContentState
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.io.File
import java.net.http.HttpResponse
import java.util.UUID

/** #151. 합성 영상만 로컬 MinIO에 넣는다. 첫 장면은 5초, 둘째는 7초다. */
@StorageApiTest
class SceneVideoLinkTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    beans: BeanFactory,
    private val contents: ContentStore,
    private val approvals: ScriptApprovals,
    private val service: ContentService,
    private val transaction: TransactionTemplate,
    private val settings: ProductionSettingsService,
) {
    private val owner = jdbc.addUser(passwords, admin = true)
    private val session = owner.openSession(port)
    private val files = AssetClient(port, session)
    private val channel = newChannel(port, session)
    private val actor = Actor(owner.id, owner.loginId, admin = true)
    private val script = ReviewedScript(beans, actor, channel)
    private val revision = script.edit()
    private val scenes = checkNotNull(contents.findRevisionByMember(script.content, 1, owner.id)).scenes
    private val base = "/api/v1/revisions/${revision.id}"
    private val path = "$base/scenes/${scenes.first().id}/video"
    private val clip = sample("scene-tone.mp4", 5000)
    private val longClip = sample("scene-silent.mp4", 7000)

    private fun sample(name: String, duration: Int) = TestFile(
        "VIDEO", "video/mp4",
        File("src/test/kotlin/foundry/domainlayer/content/application/service/$name").readBytes(), duration,
    )

    private fun get(user: TestSession = session) = request(port, "GET", "$base/scene-videos", *user.headers)
    private fun HttpResponse<String>.tag() = headers().firstValue("ETag").orElseThrow()
    private fun body(id: UUID, width: Int = 180, duration: Int = 5000, watermark: Boolean = true) =
        """{"assetId":"$id","tool":"GOOGLE_FLOW","visibleWatermark":$watermark,"width":$width,"height":320,"durationMs":$duration}"""

    private fun put(id: UUID, tag: String, user: TestSession = session, json: String = body(id)) =
        request(port, "PUT", path, *user.headers, "If-Match", tag, body = json)

    private fun delete(tag: String, user: TestSession = session) =
        request(port, "DELETE", path, *user.headers, "If-Match", tag)

    /** [fields] 를 더한 연결 요청. 소리를 모르는 화면은 [body] 만 보낸다. */
    private fun sound(id: UUID, fields: String) = body(id, duration = 7000).replace("{", "{$fields,")
    private fun HttpResponse<String>.video(): JsonNode = json("SceneVideos").at("/scenes/0/video")

    /** 소리 있음, 확인함, 완성본에 쓰는지를 차례로. */
    private fun HttpResponse<String>.voice() =
        listOf("hasAudio", "voiceChecked", "includeSourceAudio").map { video()[it].asBoolean() }

    private fun checks() = jdbc.count("audit_log WHERE channel_id = ? AND action = 'SCENE_VIDEO_VOICE_CHECKED'", channel)

    private fun choose(source: VoiceSource) {
        val saved = settings.get(actor, channel)
        settings.save(actor, channel, saved.version, saved.values.copy(chosenVoiceSource = source, voiceId = "fake-ko"), "voice")
    }

    /** P3-37. 소리와 확인은 파일에 묶인다. */
    @Test
    fun `the sound record follows the file and is kept when it is not sent`() {
        val first = files.imported(channel, longClip)
        val second = files.imported(channel, longClip)
        val silent = put(first, get().tag(), json = body(first, duration = 7000))
        assertEquals(listOf(false, false, false), silent.voice())
        val audible = put(first, silent.tag(), json = sound(first, "\"hasAudio\":true"))
        assertEquals(listOf(true, false, false), audible.voice())
        assertEquals(0, checks())

        // 확인만 바뀌어도 완성본이 달라진다
        jdbc.setContentState(script.content, ContentState.APPROVED)
        val checked = put(first, audible.tag(), json = sound(first, "\"voiceChecked\":true"))
        assertEquals(listOf(true, true, true), checked.voice())
        assertEquals(ContentState.ASSETS_PENDING, contents.findByMember(script.content, owner.id)?.state)
        assertEquals(1, checks())
        assertEquals(1, jdbc.count("audit_log WHERE action = 'SCENE_VIDEO_VOICE_CHECKED' AND safe_details ->> 'assetId' = ?", "$first"))
        assertEquals(checked.body(), get().body())

        // 소리를 모르는 화면이 같은 파일을 다시 저장한다. 다른 값을 고쳐도 확인은 남고 다시 확인한 것으로 적지 않는다
        assertEquals(checked.tag(), put(first, checked.tag(), json = body(first, duration = 7000)).tag())
        val edited = put(first, checked.tag(), json = body(first, duration = 7000, watermark = false))
        assertEquals(listOf(true, true, true), edited.voice())
        assertEquals(1, checks())

        // 다른 파일은 아직 듣지 않았다
        val replaced = put(second, edited.tag(), json = body(second, duration = 7000))
        assertEquals(listOf(false, false, false), replaced.voice())
        val both = put(second, replaced.tag(), json = sound(second, "\"hasAudio\":true,\"voiceChecked\":true"))
        assertEquals(listOf(true, true, true), both.voice())
        val back = put(first, both.tag(), json = sound(first, "\"hasAudio\":true,\"voiceChecked\":true"))
        assertEquals(listOf(true, true, true), back.voice())
        assertEquals(3, checks())

        // 소리가 없다고 고치면 확인도 거둔다
        val muted = put(first, back.tag(), json = sound(first, "\"hasAudio\":false"))
        assertEquals(listOf(false, false, false), muted.voice())
        assertEquals(listOf(true, false, false), put(first, muted.tag(), json = sound(first, "\"hasAudio\":true")).voice())
    }

    @Test
    fun `a check without sound is refused and leaves nothing`() {
        val id = files.imported(channel, longClip)
        val other = files.imported(channel, longClip)
        val empty = get()
        assertError(422, "UNPROCESSABLE_REQUEST", put(id, empty.tag(), json = sound(id, "\"voiceChecked\":true")), "/voiceChecked")
        val linked = put(id, empty.tag(), json = sound(id, "\"hasAudio\":true,\"voiceChecked\":true"))
        val silent = "\"hasAudio\":false,\"voiceChecked\":true"
        assertError(422, "UNPROCESSABLE_REQUEST", put(id, linked.tag(), json = sound(id, silent)), "/voiceChecked")
        // 앞 파일에 소리가 있었어도 새 파일에 대해서는 적은 것이 없다
        assertError(422, "UNPROCESSABLE_REQUEST", put(other, linked.tag(), json = sound(other, "\"voiceChecked\":true")), "/voiceChecked")
        for (field in listOf("hasAudio", "voiceChecked")) {
            for (value in listOf("null", "\"true\"", "1")) {
                assertError(400, "VALIDATION_FAILED", put(id, linked.tag(), json = sound(id, "\"$field\":$value")), "/$field")
            }
        }
        assertEquals(linked.body(), get().body())
        assertEquals(linked.tag(), get().tag())
        assertEquals(1, checks())
    }

    /** V36 의 컬럼을 모르는 앱은 파일만 바꾼다. 새 앱에서 다시 듣고 확인할 때까지 쓰지 않는다. */
    @Test
    fun `a file swapped by the previous version is unchecked until it is heard again`() {
        val id = files.imported(channel, longClip)
        val other = files.imported(channel, longClip)
        val fields = "\"hasAudio\":true,\"voiceChecked\":true"
        val linked = put(id, get().tag(), json = sound(id, fields))
        jdbc.sql("UPDATE scene_videos SET asset_id = ? WHERE scene_id = ?").params(other, scenes.first().id).update()
        assertEquals(other.toString(), get().video()["assetId"].asString())
        assertEquals(listOf(false, false, false), get().voice())
        assertEquals(listOf(true, true, true), put(other, linked.tag(), json = sound(other, fields)).voice())
        assertEquals(2, checks())
    }

    @Test
    fun `the final video uses the sound only while the script follows the voice of its clips`() {
        val id = files.imported(channel, longClip)
        val linked = put(id, get().tag(), json = sound(id, "\"hasAudio\":true,\"voiceChecked\":true"))
        fun answer() = get().let { it.json("SceneVideos")["voiceSource"].asString() to it.voice() }
        assertEquals("SCENE_VIDEO" to listOf(true, true, true), answer())
        choose(VoiceSource.APP_SPEECH)
        assertEquals("APP_SPEECH" to listOf(true, true, false), answer())
        val kept = put(id, linked.tag(), json = body(id, duration = 7000))
        assertEquals(linked.tag(), kept.tag())
        assertEquals(get().body(), kept.body())
        choose(VoiceSource.SCENE_VIDEO)
        assertEquals("SCENE_VIDEO" to listOf(true, true, true), answer())
    }

    private fun JsonNode.remakes() = this["scenes"].toList().map { it["remake"].booleanValue() }

    /** P3-47. 푼 적이 있고 지금 비어 있는 장면만 다시 만들 장면이다. */
    @Test
    fun `only a scene left empty after the operator unlinked it is marked for remake`() {
        val id = files.imported(channel, clip)
        val other = files.imported(channel, longClip)
        fun remakes() = get().json("SceneVideos").remakes()
        assertEquals(listOf(false, false), remakes(), "연결한 적 없는 장면")
        // 도구를 바꾼 감사 기록도 같은 장면에 남는다
        val tool = "$base/scenes/${scenes.first().id}"
        val prompt = request(port, "GET", "$tool/video-prompt", *session.headers)
        val chosen = request(
            port, "PUT", "$tool/video-tool", *session.headers, "If-Match", prompt.tag(), body = """{"tool":"GOOGLE_FLOW"}""",
        )
        assertEquals(200, chosen.statusCode(), chosen.body())
        assertEquals(1, jdbc.count("audit_log WHERE entity_type = 'SCENE' AND entity_id = ?", scenes.first().id))
        assertEquals(listOf(false, false), remakes(), "도구만 바꾼 장면")
        // 빈 장면을 풀어도 연결을 푼 것이 아니다
        assertEquals(listOf(false, false), delete(get().tag()).json("SceneVideos").remakes())

        val linked = put(id, get().tag())
        assertEquals(listOf(false, false), linked.json("SceneVideos").remakes(), "연결한 장면")
        val replaced = put(other, linked.tag(), json = body(other, duration = 7000))
        assertEquals(listOf(false, false), replaced.json("SceneVideos").remakes(), "파일만 바꾼 장면")

        val removed = delete(replaced.tag()).json("SceneVideos")
        assertEquals(listOf(true, false), removed.remakes(), "푼 장면")
        assertEquals(removed, get().json("SceneVideos"))
        val again = put(id, get().tag())
        assertEquals(listOf(false, false), again.json("SceneVideos").remakes(), "다시 연결한 장면")
        assertEquals(listOf(true, false), delete(again.tag()).json("SceneVideos").remakes(), "또 푼 장면")
    }

    /** 새 대본 버전은 장면을 새로 만든다. 그래서 풀린 장면은 운영자가 푼 것이 아니고, 앞 버전에서 푼 것도 잇지 않는다. */
    @Test
    fun `a new revision starts without scenes to remake`() {
        val id = files.imported(channel, longClip)
        val linked = put(id, get().tag(), json = body(id, duration = 7000))
        val removed = delete(linked.tag())
        assertEquals(listOf(true, false), removed.json("SceneVideos").remakes())
        fun videos(revision: UUID) = request(port, "GET", "/api/v1/revisions/$revision/scene-videos", *session.headers)
        fun HttpResponse<String>.etagVersion() = tag().trim('"').toInt()

        // 둘째 장면만 고쳐도 첫 장면의 ID 가 바뀐다
        val source = jdbc.answerOf(port, session, channel)
        val scene = scenes.last()
        val replaced = script.change {
            service.replaceScene(
                channel, script.content, removed.etagVersion(), scene.id,
                scene.content.copy(caption = "새 자막"), owner.id, "trace", source,
            )
        }
        val copied = videos(replaced.id)
        assertEquals(listOf(false, false), copied.json("SceneVideos").remakes())

        // 연결한 채로 대본 전체를 고친다
        val first = copied.json("SceneVideos").at("/scenes/0/sceneId").asString()
        val path = "/api/v1/revisions/${replaced.id}/scenes/$first/video"
        request(port, "PUT", path, *session.headers, "If-Match", copied.tag(), body = body(id, duration = 7000))
            .also { assertEquals(1, it.json("SceneVideos")["remainingScenes"].asInt()) }
        val dropped = videos(script.change {
            val version = videos(replaced.id).etagVersion()
            service.addRevision(channel, script.content, version, sampleDraft.copy(title = "새 제목"), owner.id, "trace")
        }.id).json("SceneVideos")
        assertEquals(2, dropped["remainingScenes"].asInt())
        assertEquals(listOf(false, false), dropped.remakes())
    }

    /** 감사 기록이 쌓여도 이 장면의 행만 읽는다. 채운 행은 되돌린다. */
    @Test
    fun `scenes to remake are found through the entity index`() {
        val plan = transaction.execute { status ->
            status.setRollbackOnly()
            jdbc.sql(
                """
                INSERT INTO audit_log (id, channel_id, action, entity_type, entity_id, trace_id)
                SELECT gen_random_uuid(), ?, 'SCENE_VIDEO_UNLINKED', 'SCENE', gen_random_uuid(), 'filler'
                FROM generate_series(1, 10000)
                """,
            ).param(channel).update()
            jdbc.sql("ANALYZE audit_log").update()
            jdbc.sql("EXPLAIN $FIND_SCENE_VIDEOS_SQL").param("revisionId", revision.id).param("userId", owner.id)
                .query(String::class.java).list().joinToString("\n")
        }
        assertTrue(Regex("audit_log_entity_idx.*\\n.*Index Cond: .*entity_type.*entity_id = s\\.id").containsMatchIn(plan), plan)
        assertFalse("Seq Scan on audit_log" in plan, plan)
    }

    @Test
    fun `replacing one scene carries over only the other video`() {
        val id = files.imported(channel, longClip)
        val first = put(id, get().tag(), json = sound(id, "\"hasAudio\":true,\"voiceChecked\":true"))
        val second = "$base/scenes/${scenes.last().id}/video"
        val linked = request(port, "PUT", second, *session.headers, "If-Match", first.tag(), body = body(id, duration = 7000))
        val source = jdbc.answerOf(port, session, channel)
        val scene = scenes.last()
        val updated = checkNotNull(transaction.execute {
            service.replaceScene(
                channel, script.content, linked.tag().trim('"').toInt(), scene.id,
                scene.content.copy(caption = "새 자막"), owner.id, "trace", source,
            )
        })
        val next = "/api/v1/revisions/${checkNotNull(updated.currentRevision).id}/scene-videos"
        val result = request(port, "GET", next, *session.headers).json("SceneVideos")
        assertEquals(1, result["remainingScenes"].asInt())
        assertEquals(linked.video(), result.at("/scenes/0/video"))
        assertTrue(result.at("/scenes/0/video/voiceChecked").asBoolean())
        assertTrue(result.at("/scenes/1/video").isNull)
        assertEquals(404, get().statusCode())
    }

    @Test
    fun `database rejects invalid sources even on direct writes`() {
        fun reject(id: UUID, duration: Int = 7000) {
            assertThrows(DataIntegrityViolationException::class.java) {
                jdbc.sql(
                    """
                    INSERT INTO scene_videos (channel_id, scene_id, asset_id, tool, visible_watermark, width, height, duration_ms)
                    VALUES (?, ?, ?, 'MUSE', false, 180, 320, ?)
                    """,
                ).params(channel, scenes.last().id, id, duration).update()
            }
        }
        reject(files.created(channel, longClip))
        reject(files.imported(channel, TestFile.png()))
        reject(files.imported(newChannel(port, session), longClip))
        reject(files.imported(channel, clip))
        reject(files.imported(channel, longClip), 6999)
    }

    @Test
    fun `all scenes ready does not approve the content and metadata edits invalidate approval`() {
        val id = files.imported(channel, longClip)
        val first = put(id, get().tag(), json = body(id, duration = 7000))
        val second = "$base/scenes/${scenes.last().id}/video"
        val linked = request(port, "PUT", second, *session.headers, "If-Match", first.tag(), body = body(id, duration = 7000))
        val status = linked.json("SceneVideos")
        assertEquals(0, status["remainingScenes"].asInt())
        assertTrue(status["scenes"].all { it["ready"].asBoolean() })
        assertNotEquals(ContentState.APPROVED, contents.findByMember(script.content, owner.id)?.state)
        jdbc.setContentState(script.content, ContentState.APPROVED)
        val changed = put(id, linked.tag(), json = body(id, duration = 7000, watermark = false))
        assertNotEquals(linked.tag(), changed.tag())
        assertEquals(ContentState.ASSETS_PENDING, contents.findByMember(script.content, owner.id)?.state)
        assertTrue(changed.json("SceneVideos").at("/scenes/1/video/visibleWatermark").asBoolean())
    }

    @Test
    fun `link replace and unlink preserve the script and source but invalidate the final video`() {
        val approval = script.decide(revision)
        val editor = jdbc.addUser(passwords)
        jdbc.addMember(channel, editor, "EDITOR")
        val edit = editor.openSession(port)
        val original = files.imported(channel, clip)
        val other = files.imported(channel, longClip)
        val initial = get()
        val empty = initial.json("SceneVideos")
        assertEquals(2, empty["remainingScenes"].asInt())
        assertTrue(empty.at("/scenes/0/video").isNull)
        val linked = put(original, initial.tag(), edit)
        val ready = linked.json("SceneVideos")
        assertEquals(1, ready["remainingScenes"].asInt())
        assertTrue(ready.at("/scenes/0/ready").asBoolean())
        val video = ready.at("/scenes/0/video")
        assertEquals(original.toString(), video["assetId"].asString())
        assertEquals("GOOGLE_FLOW", video["tool"].asString())
        assertTrue(video["visibleWatermark"].asBoolean())
        assertEquals(false, video["includeSourceAudio"].asBoolean())
        assertEquals(ready, get().json("SceneVideos"))
        assertNotEquals(initial.tag(), linked.tag())
        assertEquals(409, delete(initial.tag()).statusCode())

        // 최종 승인 API가 아직 없어 상태만 재현한다. 같은 값을 다시 보내면 승인을 보존한다.
        jdbc.setContentState(script.content, ContentState.APPROVED)
        fun state() = contents.findByMember(script.content, owner.id)?.state
        assertEquals(linked.tag(), put(original, linked.tag()).tag())
        assertEquals(ContentState.APPROVED, state())
        val changed = put(other, linked.tag(), edit, body(other, duration = 7000, watermark = false))
        assertEquals(false, changed.json("SceneVideos").at("/scenes/0/video/visibleWatermark").asBoolean())
        assertEquals(ContentState.ASSETS_PENDING, state())
        assertEquals(409, put(original, linked.tag()).statusCode())
        assertEquals(other.toString(), get().json("SceneVideos").at("/scenes/0/video/assetId").asString())
        jdbc.setContentState(script.content, ContentState.APPROVED)
        val removed = delete(changed.tag(), edit)
        val left = removed.json("SceneVideos")
        assertEquals(2, left["remainingScenes"].asInt())
        assertTrue(left.at("/scenes/0/video").isNull)
        assertEquals(empty.at("/scenes/1"), left.at("/scenes/1"))
        assertEquals(ContentState.ASSETS_PENDING, state())
        assertEquals(removed.tag(), delete(removed.tag()).tag())
        assertNotEquals(initial.tag(), removed.tag())
        assertEquals(approval, approvals.findEffective(channel, revision.id)?.id)
        assertArrayEquals(clip.bytes, files.content(original).body())
        assertEquals("READY", files.get(other).asset(200)["status"].asString())
    }

    @Test
    fun `reject unauthorised cross channel pending non video and unsuitable clips without changing the version`() {
        val outsider = jdbc.addUser(passwords)
        val viewer = outsider.openSession(port)
        assertEquals(404, get(viewer).statusCode())
        jdbc.addMember(channel, outsider, "VIEWER")
        val tag = get(viewer).tag()
        val id = files.imported(channel, clip)
        val foreign = files.imported(newChannel(port, session), clip)
        assertEquals(403, put(id, tag, viewer).statusCode())
        assertEquals(403, delete(tag, viewer).statusCode())
        val missing = put(UUID.randomUUID(), tag)
        val hidden = put(foreign, tag)
        assertEquals(404, hidden.statusCode())
        assertEquals(errorWithoutTraceId(missing), errorWithoutTraceId(hidden))
        assertEquals(422, put(files.created(channel, clip), tag).statusCode())
        assertEquals(422, put(files.imported(channel, TestFile.png()), tag).statusCode())
        assertEquals(422, put(id, tag, json = body(id, width = 181)).statusCode())
        assertEquals(422, put(id, tag, json = body(id, duration = 4999)).statusCode())
        // 7초라고 다시 적어도 파일 등록 때 적은 길이는 5초다.
        val second = "$base/scenes/${scenes.last().id}/video"
        assertEquals(422, request(port, "PUT", second, *session.headers, "If-Match", tag, body = body(id, duration = 7000)).statusCode())
        assertEquals(400, request(port, "DELETE", path, *session.headers).statusCode())
        assertEquals(400, put(id, "*").statusCode())
        assertEquals(400, put(id, tag, json = body(id).replace("true", "null")).statusCode())
        assertEquals(400, put(id, tag, json = body(id).replace("{", """{"includeSourceAudio":true,""")).statusCode())
        assertEquals(tag, get().tag())
        jdbc.setContentState(script.content, ContentState.SCHEDULED)
        assertEquals(409, put(id, tag).statusCode())
        assertEquals(tag, get().tag())
    }

    @Test
    fun `old revisions and unrelated scenes are hidden and writes require csrf`() {
        val id = files.imported(channel, clip)
        val before = get().tag()
        val wrong = "$base/scenes/${UUID.randomUUID()}/video"
        assertEquals(404, request(port, "PUT", wrong, *session.headers, "If-Match", before, body = body(id)).statusCode())
        assertEquals(403, request(port, "DELETE", path, "Cookie", session.cookie, "If-Match", before).statusCode())
        script.edit()
        assertEquals(404, get().statusCode())
        assertEquals(404, put(id, before).statusCode())
    }

    @Test
    fun `archived contents and channels allow reads only even on an empty scene`() {
        val id = files.imported(channel, clip)
        for (target in listOf("contents/${script.content}", "channels/$channel")) {
            val archive = "/api/v1/$target/archive"
            assertEquals(204, request(port, "PUT", archive, *session.headers).statusCode())
            val tag = get().tag()
            assertEquals(409, delete(tag).statusCode())
            assertEquals(409, put(id, tag).statusCode())
            assertEquals(204, request(port, "DELETE", archive, *session.headers).statusCode())
        }
    }

    @Test
    fun `only one concurrent writer can consume the same version`() {
        val ids = listOf(clip, longClip).map { files.imported(channel, it) }
        val tag = get().tag()
        val results = concurrently(2) { put(ids[it], tag) }
        assertEquals(listOf(200, 409), results.map { it.statusCode() }.sorted())
        assertEquals(results.single { it.statusCode() == 200 }.body(), get().body())
    }
}
