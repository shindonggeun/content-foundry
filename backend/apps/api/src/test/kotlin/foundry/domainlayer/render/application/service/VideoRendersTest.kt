package foundry.domainlayer.render.application.service

import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.asset.application.service.GeneratedFile
import foundry.domainlayer.asset.domain.model.ImportFormat
import foundry.domainlayer.asset.domain.model.NewAsset
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.job.domain.model.JobProblem
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.render.adapter.out.remotion.RemotionEngine
import foundry.domainlayer.render.application.port.out.RenderEngine
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.application.port.out.RenderWorkspace
import foundry.domainlayer.render.domain.model.RejectedStage
import foundry.domainlayer.render.domain.model.RenderDiskFullException
import foundry.domainlayer.render.domain.model.RenderFailedException
import foundry.domainlayer.render.domain.model.RenderMemoryExceededException
import foundry.domainlayer.render.domain.model.RenderProblem
import foundry.domainlayer.render.domain.model.RenderProblemCode
import foundry.domainlayer.render.domain.model.RenderRejectedException
import foundry.domainlayer.render.domain.model.RenderRequest
import foundry.domainlayer.render.domain.model.RenderTimeoutException
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.global.hash.sha256Hex
import foundry.support.Contracts
import foundry.support.FakeRenderer
import foundry.support.StorageApiTest
import foundry.support.TestMinio
import foundry.support.addChannel
import foundry.support.count
import foundry.support.failingAfter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.io.InputStream
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** 어디에서 멈춰도 완성본은 한 번만 저장되고, 행은 저장된 파일을 가리킨다. 실행기의 동작은 RemotionEngineTest 가 본다. */
@StorageApiTest
class VideoRendersTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val transactions: TransactionTemplate,
    private val assets: AssetStore,
    private val storage: ObjectStorage,
    private val inputs: RenderInputReader,
) {
    @TempDir
    lateinit var root: Path

    private val files = GeneratedAssets(assets, storage)
    private val channel = jdbc.addChannel()

    private class Source(val file: GeneratedFile, val sha256: String, val durationMs: Int?, val rights: RightsStatus)

    private fun engine() = RemotionEngine(FakeRenderer.settings(root), pollInterval = Duration.ofMillis(50))

    private fun renders(storage: ObjectStorage = this.storage, engine: RenderEngine = engine(), inputs: RenderInputReader = this.inputs) =
        VideoRenders(inputs, engine, storage, GeneratedAssets(assets, storage))

    /** [stored] 가 null 이면 행만 있고 파일이 없다. */
    private fun source(
        format: ImportFormat = ImportFormat.WAV, mode: SourceMode = SourceMode.LOCAL, rights: RightsStatus = RightsStatus.CLEARED,
        channelId: UUID = channel, content: String = "파일 ${UUID.randomUUID()}", stored: String? = content,
    ): Source {
        val file = GeneratedFile(channelId, UUID.randomUUID(), format)
        stored?.let { files.put(file, it.toByteArray()) }
        val bytes = content.toByteArray()
        val durationMs = if (format == ImportFormat.PNG) null else 1_500
        transactions.executeWithoutResult {
            files.record(file, sha256Hex(bytes), bytes.size.toLong(), durationMs, mode, rights, "시험")
        }
        return Source(file, sha256Hex(bytes), durationMs, rights)
    }

    private fun pendingSource(): Source {
        val file = GeneratedFile(channel, UUID.randomUUID(), ImportFormat.PNG)
        val sha256 = sha256Hex(byteArrayOf(1))
        assets.insert(
            NewAsset(
                file.assetId, channel, file.format.kind, file.format.mediaType, FinalKey(channel, file.assetId, "png"), sha256, 1,
                null, SourceMode.LOCAL, RightsStatus.CLEARED, "시험", Duration.ofHours(1),
            ),
        )
        return Source(file, sha256, null, RightsStatus.CLEARED)
    }

    private fun Source.entry(name: String, vararg changed: Pair<String, Any?>): Map<String, Any?> = (
        mapOf(
            "id" to file.assetId.toString(), "kind" to file.format.kind.name, "file" to "$name.${file.format.extension}",
            "sha256" to sha256, "durationMs" to durationMs, "rightsStatus" to rights.name,
        ) + changed
        ).filterValues { it != null }

    private fun request(vararg entries: Map<String, Any?>, channelId: UUID = channel, renderKey: String = "revision-1", soundPlan: String? = null) =
        RenderRequest(channelId, renderKey, Contracts.json.writeValueAsString(mapOf("schemaVersion" to 1, "assets" to entries)), soundPlan)

    /** 소리 계획이 없는 렌더 한 번. */
    private fun VideoRenders.render(request: RenderRequest): StoredRender = prepare(request.channelId, request.timelineJson) { it.render(request) }

    private fun record(stored: StoredRender) = Contracts.json.readTree(stored.video.recordJson)

    private fun StoredRender.bytes() = storage.open(FinalKey(channel, assetId, "mp4")).use(InputStream::readAllBytes)

    private fun savedRights(stored: StoredRender) =
        jdbc.sql("SELECT rights_status FROM assets WHERE id = ?").param(stored.assetId).query(String::class.java).single()

    private fun assertPermanent(code: String, render: () -> Unit) =
        assertThrows(PermanentJobException::class.java, render).also { assertEquals(code, it.errorCode) }

    private fun assertRetryable(code: String, render: () -> Unit) =
        assertThrows(RetryableJobException::class.java, render).also { assertEquals(code, it.errorCode) }

    @Test
    fun `완성본을 저장하고 부르는 쪽의 트랜잭션에서 기록한다`() {
        val image = source(ImportFormat.PNG)
        val voice = source()
        val request = request(image.entry("scene-1"), voice.entry("voice-1"), soundPlan = """{"id":"plan-1"}""")
        val renders = renders()
        assertThrows(IllegalStateException::class.java) { transactions.execute { renders.render(request) } }

        val stored = renders.render(request)
        assertEquals(request.assetId, stored.assetId)
        assertEquals(
            setOf("scene-1.png:${image.sha256}", "voice-1.wav:${voice.sha256}"),
            FakeRenderer.inputFiles(record(stored)["inputs"]).toSet(),
        )
        assertEquals("plan-1", record(stored)["soundPlanId"].stringValue())
        assertEquals(stored.video.sha256, sha256Hex(stored.bytes()))

        assertThrows(IllegalStateException::class.java) { renders.record(stored) }
        assertEquals(0, jdbc.count("assets WHERE id = ?", stored.assetId))
        transactions.executeWithoutResult { renders.record(stored) }
        val saved = jdbc.sql("SELECT * FROM assets WHERE id = ?").param(stored.assetId).query().singleRow()
        assertEquals(
            listOf(channel, "READY", "VIDEO", "video/mp4", stored.video.sha256, stored.video.sizeBytes, 1_235, "LOCAL", "CLEARED"),
            listOf("channel_id", "status", "kind", "media_type", "sha256", "size_bytes", "duration_ms", "source_mode", "rights_status")
                .map(saved::get),
        )
    }

    /** 자리를 바꾸는 값이 빠지면 다른 대본의 완성본을 이 대본의 것으로 쓴다. */
    @Test
    fun `완성본의 자리는 채널과 키, 타임라인, 소리 계획으로 정한다`() {
        val entry = mapOf<String, Any?>("id" to "a")
        val base = request(entry)
        assertEquals(base.assetId, request(entry).assetId)
        val others = listOf(
            request(entry, channelId = UUID.randomUUID()), request(entry, renderKey = "revision-2"), request(),
            request(entry, soundPlan = "{}"),
        )
        assertEquals(5, (others + base).map { it.assetId }.toSet().size)
    }

    enum class Change(vararg val fields: Pair<String, Any?>) {
        ID("id" to UUID.randomUUID().toString()), NO_UUID("id" to "voice"), KIND("kind" to "VIDEO"),
        SHA("sha256" to "0".repeat(64)), DURATION("durationMs" to 1_501), NO_DURATION("durationMs" to null),
        RIGHTS("rightsStatus" to "CLEARED"), UNKNOWN_RIGHTS("rightsStatus" to "PUBLIC"), EXTENSION("file" to "voice-1.mp3"), PATH("file" to "../voice-1.wav"),
        NO_FILE("file" to null),
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `저장 기록과 다른 타임라인은 렌더하지 않는다`(change: Change) {
        val voice = source(rights = RightsStatus.REVIEW_REQUIRED)
        assertPermanent("RENDER_INPUT_REJECTED") {
            renders(engine = NoEngine).render(request(voice.entry("voice-1", *change.fields)))
        }
    }

    @Test
    fun `다른 채널이거나 확정되지 않았거나 겹치는 파일은 렌더하지 않는다`() {
        val renders = renders(engine = NoEngine)
        val voice = source()
        val foreign = source(channelId = jdbc.addChannel())
        val pending = pendingSource()
        val rejected = listOf(
            request(foreign.entry("voice-1")), request(pending.entry("scene-1")), request(),
            request(voice.entry("voice-1"), voice.entry("voice-2")), request(voice.entry("voice-1"), source().entry("voice-1")),
            RenderRequest(channel, "revision-1", "{"),
        )
        rejected.forEach { assertPermanent("RENDER_INPUT_REJECTED") { renders.render(it) } }
    }

    /** 앞 실행은 기록하기 전에 멈췄거나 저장의 응답을 잃었다. 인코딩은 할 때마다 다른 바이트를 만든다. */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `저장하고 멈춘 완성본을 다시 인코딩하지 않는다`(responseLost: Boolean) {
        val request = request(source().entry("voice-1"))
        if (responseLost) {
            val losing = object : ObjectStorage by storage {
                override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean {
                    storage.putIfAbsent(key, body, length, mediaType, timeout)
                    throw StorageUnavailableException("응답을 잃었다")
                }
            }
            assertRetryable("RENDER_STORAGE_UNAVAILABLE") { renders(losing).render(request) }
        } else {
            renders().render(request)
        }
        val left = TestMinio.objects("channels/$channel/assets/${request.assetId}/").single()

        val readOnly = object : ObjectStorage by storage {
            override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean =
                error("다시 올리지 않는다")
        }
        val stored = renders(readOnly).render(request)
        assertEquals(false, record(stored)["encoded"].booleanValue())
        assertEquals(left.size() to sha256Hex(stored.bytes()), stored.video.sizeBytes to stored.video.sha256)
    }

    @Test
    fun `다른 실행이 먼저 저장하면 그 파일을 검사해 쓴다`() {
        val request = request(source().entry("voice-1"))
        val late = object : ObjectStorage by storage {
            override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean {
                renders().render(request)
                return storage.putIfAbsent(key, body, length, mediaType, timeout)
            }
        }
        val stored = renders(late).render(request)
        assertEquals(false to sha256Hex(stored.bytes()), record(stored)["encoded"].booleanValue() to stored.video.sha256)
    }

    @ParameterizedTest
    @CsvSource(
        "LOCAL, CLEARED, OFFICIAL_API, CLEARED, LOCAL, CLEARED",
        "MANUAL_IMPORT, REVIEW_REQUIRED, LOCAL, CLEARED, LOCAL, REVIEW_REQUIRED",
        "MANUAL_IMPORT, REVIEW_REQUIRED, LOCAL, NOT_PUBLISHABLE, LOCAL, NOT_PUBLISHABLE",
        "MOCK, NOT_PUBLISHABLE, LOCAL, CLEARED, MOCK, NOT_PUBLISHABLE",
    )
    fun `완성본은 가장 나쁜 권리와 모의 여부를 물려받는다`(
        mode1: SourceMode, rights1: RightsStatus, mode2: SourceMode, rights2: RightsStatus, mode: SourceMode, rights: RightsStatus,
    ) {
        val first = source(ImportFormat.PNG, mode1, rights1)
        val second = source(ImportFormat.WAV, mode2, rights2)
        val renders = renders()
        val stored = renders.render(request(first.entry("scene-1"), second.entry("voice-1")))
        assertEquals(mode to rights, stored.sourceMode to stored.rightsStatus)
        transactions.executeWithoutResult { renders.record(stored) }
    }

    /** 상업 이용이 안 되는 요금제의 음성은 파일의 권리가 CLEARED 여도 타임라인에 NOT_PUBLISHABLE 로 적는다. */
    @Test
    fun `저장 기록보다 나쁘게 적은 권리를 완성본이 물려받는다`() {
        val voice = source()
        val renders = renders()
        val stored = renders.render(request(voice.entry("voice-1", "rightsStatus" to "NOT_PUBLISHABLE")))
        assertEquals(RightsStatus.NOT_PUBLISHABLE, stored.rightsStatus)
        transactions.executeWithoutResult { renders.record(stored) }
        assertEquals("NOT_PUBLISHABLE", savedRights(stored))
    }

    /** 렌더와 자리 대기는 몇십 분이 걸릴 수 있다. */
    @Test
    fun `렌더하는 동안 철회된 권리를 기록한다`() {
        val voice = source()
        val renders = renders()
        val stored = renders.render(request(voice.entry("voice-1")))
        assertEquals(RightsStatus.CLEARED, stored.rightsStatus)
        jdbc.sql("UPDATE assets SET rights_status = 'NOT_PUBLISHABLE' WHERE id = ?").param(voice.file.assetId).update()
        transactions.executeWithoutResult { renders.record(stored) }
        assertEquals("NOT_PUBLISHABLE", savedRights(stored))
    }

    /** 계획에 든 소리도 완성본의 재료다. 다시 렌더해도 파일은 한 번만 받는다. */
    @Test
    fun `소리 파일도 넣고 권리를 물려받는다`() {
        val voice = source()
        val song = source(ImportFormat.MP3)
        val sounds = inputs.find(channel, listOf(song.file.assetId))
        val base = request(voice.entry("voice-1"))
        val planned = request(voice.entry("voice-1"), song.entry("${song.file.assetId}"), soundPlan = """{"id":"plan-1"}""")
        val opened = mutableListOf<ObjectKey>()
        val counting = object : ObjectStorage by storage {
            override fun open(key: ObjectKey, range: ByteRange?) = storage.open(key, range).also { opened += key }
        }
        val renders = renders(counting)
        val stored = renders.prepare(channel, base.timelineJson) { draft ->
            assertEquals(FakeRenderer.VOICE_LUFS, draft.measureVoices())
            draft.render(planned, sounds)
            draft.render(planned, sounds)
        }
        assertEquals(1, opened.count { it == song.file.key })
        assertEquals(planned.assetId to false, stored.assetId to record(stored)["encoded"].booleanValue())
        assertEquals("${song.file.assetId}.mp3:${song.sha256}", FakeRenderer.inputFiles(record(stored)["inputs"]).single { ".mp3" in it })
        assertEquals(RightsStatus.CLEARED, stored.rightsStatus)

        jdbc.sql("UPDATE assets SET rights_status = 'NOT_PUBLISHABLE' WHERE id = ?").param(song.file.assetId).update()
        transactions.executeWithoutResult { renders.record(stored) }
        assertEquals("NOT_PUBLISHABLE", savedRights(stored))
        val note = jdbc.sql("SELECT source_note FROM assets WHERE id = ?").param(stored.assetId).query(String::class.java).single()
        assertEquals("완성본 타임라인 ${record(stored)["timelineSha256"].stringValue()}", note)
    }

    @ParameterizedTest
    @ValueSource(strings = ["바뀐 내용", "짧음", "접수한 것보다 긴 내용이 저장돼 있다", ""])
    fun `저장된 입력이 기록과 다르거나 없으면 다시 하지 않는다`(stored: String) {
        val broken = source(content = "처음 내용", stored = stored.ifEmpty { null })
        val request = request(broken.entry("voice-1"))
        assertPermanent("RENDER_INPUT_CORRUPTED") { renders().render(request) }
        assertEquals(0, TestMinio.objects("channels/$channel/assets/${request.assetId}/").size)
    }

    @Test
    fun `읽다가 끊긴 저장소와 멈춘 DB 는 다시 시도한다`() {
        val request = request(source().entry("voice-1"))
        val broken = object : ObjectStorage by storage {
            override fun open(key: ObjectKey, range: ByteRange?) = failingAfter(storage.open(key, range), 3)
        }
        assertRetryable("RENDER_STORAGE_UNAVAILABLE") { renders(broken).render(request) }
        val stopped = RenderInputReader { _, _ -> error("DB 가 멈췄다") }
        assertRetryable("RENDER_DATABASE_UNAVAILABLE") { renders(inputs = stopped).render(request) }
    }

    /** 이유 문장은 화면에 보일 수 있게 원인에 남는다. */
    @Test
    fun `실행기의 실패를 다시 할 수 있는 것과 없는 것으로 나눈다`() {
        val request = request(source().entry("voice-1"))
        fun failing(failure: Exception) = renders(engine = object : RenderEngine {
            override fun <T> use(inputBytes: Long, work: (RenderWorkspace) -> T): T = throw failure
        })
        listOf(RejectedStage.INPUT to "RENDER_INPUT_REJECTED", RejectedStage.CHECK to "RENDER_CHECK_FAILED").forEach { (stage, code) ->
            val problems = listOf(RenderProblem(RenderProblemCode.CAPTION_OVERFLOW, 1), RenderProblem(RenderProblemCode.VIDEO_SILENT))
            val rejected = RenderRejectedException(stage, "자막이 화면을 벗어납니다", problems)
            val failure = assertPermanent(code) { failing(rejected).render(request) }
            assertSame(rejected, failure.cause)
            assertEquals(listOf(JobProblem("CAPTION_OVERFLOW", 1), JobProblem("VIDEO_SILENT")), failure.problems)
        }
        mapOf(
            RenderTimeoutException(Duration.ofMinutes(15)) to "RENDER_TIMEOUT",
            RenderMemoryExceededException(1) to "RENDER_MEMORY_EXCEEDED",
            RenderDiskFullException("부족") to "RENDER_DISK_FULL",
            RenderFailedException("종료 코드 1") to "RENDER_FAILED",
            IllegalStateException() to "RENDER_FAILED",
        ).forEach { (failure, code) ->
            assertSame(failure, assertRetryable(code) { failing(failure).render(request) }.cause)
        }
        val interrupted = InterruptedException()
        assertSame(interrupted, assertThrows(InterruptedException::class.java) { failing(interrupted).render(request) })
    }

    private object NoEngine : RenderEngine {
        override fun <T> use(inputBytes: Long, work: (RenderWorkspace) -> T): T = error("렌더하지 않는다")
    }
}
