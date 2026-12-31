package foundry.domainlayer.render.adapter.out.remotion

import foundry.domainlayer.render.application.port.out.RenderWorkspace
import foundry.domainlayer.render.domain.model.RejectedStage
import foundry.domainlayer.render.domain.model.RenderDiskFullException
import foundry.domainlayer.render.domain.model.RenderFailedException
import foundry.domainlayer.render.domain.model.RenderMemoryExceededException
import foundry.domainlayer.render.domain.model.RenderProblemCode
import foundry.domainlayer.render.domain.model.RenderRejectedException
import foundry.domainlayer.render.domain.model.RenderTimeoutException
import foundry.domainlayer.render.domain.model.RenderedVideo
import foundry.global.hash.sha256Hex
import foundry.support.Contracts
import foundry.support.FakeRenderer
import foundry.support.FakeRenderer.Scenario
import foundry.support.ReviewedProduction
import foundry.support.eventually
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** 실제 Remotion 은 부르지 않는다. 실행기와의 약속은 [FakeRenderer] 가 대신 지키거나 어긴다. */
class RemotionEngineTest {
    @TempDir
    lateinit var root: Path

    private val jobs get() = root.resolve("jobs")

    private fun engine(settings: RemotionSettings = FakeRenderer.settings(root)) =
        RemotionEngine(settings, pollInterval = Duration.ofMillis(50), stopGrace = Duration.ofMillis(300))

    private fun timeline(scenario: Scenario) = """{"scenario":"$scenario"}"""

    private fun RemotionEngine.render(scenario: Scenario, soundPlan: String? = null, prepare: (RenderWorkspace) -> Unit = {}): RenderedVideo =
        use(0) {
            prepare(it)
            it.render(timeline(scenario), soundPlan)
        }

    private fun results() = jobs.listDirectoryEntries("render-*").single().resolve("out").listDirectoryEntries().map { it.name }.toSet()

    private fun record(video: RenderedVideo) = Contracts.json.readTree(video.recordJson)

    @AfterEach
    fun `작업 폴더와 실행기, 자손이 남지 않는다`() {
        if (jobs.exists()) assertEquals(emptyList<Path>(), jobs.listDirectoryEntries("render-*"))
        listOfNotNull(FakeRenderer.rendererPid(root), FakeRenderer.childPid(root)).forEach { pid ->
            eventually { ProcessHandle.of(pid).map { !it.isAlive }.orElse(true) }
        }
    }

    @Test
    fun `입력을 넘기고 확인한 결과를 돌려준다`() {
        val voice = "음성".toByteArray()
        engine().use(voice.size.toLong()) { workspace ->
            workspace.addInput("voice-1.wav", voice.inputStream())
            val video = workspace.render(timeline(Scenario.SUCCEED), null)
            val bytes = workspace.open().use(InputStream::readAllBytes)
            assertEquals(listOf(sha256Hex(bytes), bytes.size.toLong(), 1_235), listOf(video.sha256, video.sizeBytes, video.durationMs))
            assertEquals(listOf("voice-1.wav:${sha256Hex(voice)}"), FakeRenderer.inputFiles(record(video)["inputs"]))
            assertEquals("--tabs 2", record(video)["options"].stringValue())
        }
    }

    /** 적용한 뒤의 타임라인 해시는 알 수 없으므로 계획의 ID 를 비교하고, 해시는 실행기가 적은 것을 돌려준다. */
    @Test
    fun `소리 계획을 주면 그 계획으로 만든 결과만 받는다`() {
        val video = engine().render(Scenario.SUCCEED, PLAN)
        assertEquals("plan-1", record(video)["soundPlanId"].stringValue())
        assertEquals(record(video)["timelineSha256"].stringValue(), video.timelineSha256)
        assertNotEquals(sha256Hex(timeline(Scenario.SUCCEED).toByteArray()), video.timelineSha256)
        listOf(Scenario.WRONG_SOUND_PLAN, Scenario.WRONG_TIMELINE).forEach {
            assertThrows(RenderFailedException::class.java) { engine().render(it, PLAN) }
        }
        val rejected = assertThrows(RenderRejectedException::class.java) { engine().render(Scenario.SUCCEED, "{}") }
        assertEquals(RejectedStage.INPUT, rejected.stage)
    }

    @Test
    fun `저장한 완성본을 주면 그 파일만 결과로 받는다`() {
        val existing = engine().use(0) { workspace ->
            workspace.render(timeline(Scenario.SUCCEED), null)
            workspace.open().use(InputStream::readAllBytes)
        }
        val video = engine().render(Scenario.SUCCEED) { it.addExisting(existing.inputStream()) }
        assertEquals(sha256Hex(existing) to false, video.sha256 to record(video)["encoded"].booleanValue())
        assertThrows(RenderFailedException::class.java) {
            engine().render(Scenario.REENCODE_EXISTING) { it.addExisting(existing.inputStream()) }
        }
    }

    @Test
    fun `목소리를 잰 폴더에서 이어서 렌더한다`() {
        engine().use(0) { workspace ->
            workspace.addInput("voice-1.wav", "음성".byteInputStream())
            assertEquals(FakeRenderer.VOICE_LUFS, workspace.measureVoices(timeline(Scenario.SUCCEED)))
            val video = workspace.render(timeline(Scenario.SUCCEED), PLAN)
            assertEquals(1, record(video)["inputs"].size())
            assertEquals(setOf("video.json", "video.mp4"), results())
        }
        assertEquals(null, engine().use(0) { it.measureVoices(timeline(Scenario.NO_VOICE)) })
    }

    @ParameterizedTest
    @ValueSource(strings = ["LOUD_VOICE", "FRACTIONAL_VOICE", "TEXT_VOICE"])
    fun `믿을 수 없는 음량은 받지 않는다`(scenario: Scenario) {
        val failed = assertThrows(RenderFailedException::class.java) { engine().use(0) { it.measureVoices(timeline(scenario)) } }
        assertTrue(failed.message!!.contains("목소리의 음량"), failed.message)
    }

    @Test
    fun `재다가 거절되거나 죽으면 렌더와 같이 알린다`() {
        val rejected = assertThrows(RenderRejectedException::class.java) {
            engine().use(0) { it.measureVoices(timeline(Scenario.REJECT_INPUT)) }
        }
        assertEquals(RejectedStage.INPUT, rejected.stage)
        assertThrows(RenderFailedException::class.java) { engine().use(0) { it.measureVoices(timeline(Scenario.CRASH)) } }
    }

    /** 앞의 거절이나 계획, 저장한 완성본이 남으면 다른 입력의 결과를 이 입력의 것으로 받는다. */
    @Test
    fun `거절된 뒤에 다시 렌더하면 앞의 것을 이어 쓰지 않는다`() {
        engine().use(0) { workspace ->
            workspace.addExisting(ReviewedProduction.CLIP.inputStream())
            assertThrows(RenderRejectedException::class.java) { workspace.render(timeline(Scenario.REJECT_INPUT), PLAN) }
            val video = workspace.render(timeline(Scenario.SUCCEED), null)
            assertEquals(true to false, record(video)["encoded"].booleanValue() to record(video).has("soundPlanId"))
            assertEquals(setOf("video.json", "video.mp4"), results())
        }
    }

    @Test
    fun `환경변수는 정해 둔 것만 넘긴다`() {
        val browser = root.resolve("chromium").toAbsolutePath()
        val passed = record(engine(FakeRenderer.settings(root, browser = browser)).render(Scenario.SUCCEED))["environment"]
        // 운영체제가 스스로 더하는 이름은 뺀다
        val names = passed.propertyNames() - setOf("SystemRoot", "SYSTEMROOT", "__CF_USER_TEXT_ENCODING")
        assertEquals(setOf("PATH", "HOME", "TMPDIR", "NODE_ENV", "REMOTION_BROWSER_EXECUTABLE"), names.toSet())
        assertTrue((System.getenv().keys - names).isNotEmpty(), "이 JVM 에 넘기지 않을 환경변수가 없어 확인한 것이 없다")
        assertTrue(passed["HOME"].stringValue().endsWith("/tmp"))
        assertEquals(passed["HOME"], passed["TMPDIR"])
    }

    @ParameterizedTest
    @CsvSource("REJECT_INPUT, INPUT, CAPTION_OVERFLOW(장면 3)", "REJECT_CHECK, CHECK, 'VOICE_UNDER_MUSIC(장면 2), VIDEO_SILENT'")
    fun `거절은 단계와 이유와 장면을 남기고 문구는 메시지에 넣지 않는다`(scenario: Scenario, stage: RejectedStage, problems: String) {
        val rejected = assertThrows(RenderRejectedException::class.java) { engine().render(scenario) }
        assertEquals(stage to "자막이 화면을 벗어납니다", rejected.stage to rejected.reason)
        assertEquals("렌더가 거절됐습니다: $stage $problems", rejected.message)
        val shortLu = if (stage == RejectedStage.CHECK) listOf(0.1, null) else listOf(null)
        assertEquals(shortLu, rejected.problems.map { it.shortLu })
    }

    /** `problems.ts` 에만 있는 코드가 오면 거절을 모르는 실패로 보고 헛되이 다시 렌더한다. */
    @Test
    fun `실행기와 같은 코드를 안다`() {
        val source = Path.of("../../../workers/render/src/problems.ts").readText()
        val codes = Regex("'([A-Z_]+)'").findAll(source.substringAfter("type ProblemCode =").substringBefore(';')).map { it.groupValues[1] }
        assertEquals(codes.toList(), RenderProblemCode.entries.map { it.name })
    }

    @ParameterizedTest
    @CsvSource(
        "CRASH, 종료 코드 7", "REJECT_UNKNOWN, 거절 이유", "REJECT_UNKNOWN_CODE, 거절 이유", "REJECT_NO_CODE, 거절 이유",
        "REJECT_BAD_SCENE, 거절 이유", "REJECT_ZERO_SCENE, 거절 이유", "REJECT_NULL_SCENE, 거절 이유",
        "REJECT_ZERO_SHORT, 거절 이유", "REJECT_BAD_SHORT, 거절 이유", "WRONG_HASH, 영상의 해시", "WRONG_SIZE, 영상의 크기",
        "WRONG_TIMELINE, 타임라인의 해시", "SILENT, 음량", "EMPTY_VIDEO, 결과 파일의 크기", "NOT_MP4, 영상의 형식",
        "NO_RECORD, 결과 파일을 읽지", "BROKEN_RECORD, 기록을 읽지", "HUGE_RECORD, 결과 파일의 크기",
    )
    fun `이유를 모르거나 믿을 수 없는 결과는 받지 않는다`(scenario: Scenario, reason: String) {
        val failed = assertThrows(RenderFailedException::class.java) { engine().render(scenario) }
        assertTrue(failed.message!!.contains(reason), failed.message)
    }

    @Test
    fun `실패의 원인은 마지막 하나만 파일에 남긴다`() {
        val kept = jobs.resolve("last-failure.log")
        assertThrows(RenderRejectedException::class.java) { engine().render(Scenario.REJECT_INPUT) }
        assertEquals("자막이 화면을 벗어납니다\n", kept.readText())
        repeat(2) { assertThrows(RenderFailedException::class.java) { engine().render(Scenario.CRASH) } }
        assertTrue(kept.readText().endsWith("실행기가 죽었습니다\n"))
        assertEquals(1024L * 1024, Files.size(kept))
        if (!OS.WINDOWS.isCurrentOs) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(kept)))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(jobs)))
        }
    }

    /** 음악을 낮춰 다시 만들었다. 앞 작업이 실패한 원인을 지우지 않는다. */
    @Test
    fun `다시 만들어 성공하면 앞의 거절은 남기지 않는다`() {
        engine().use(0) { workspace ->
            assertThrows(RenderRejectedException::class.java) { workspace.render(timeline(Scenario.REJECT_INPUT), null) }
            workspace.render(timeline(Scenario.SUCCEED), null)
        }
        assertFalse(Files.exists(jobs.resolve("last-failure.log")))
    }

    /** 더 길면 Chromium 이 소켓을 만들지 못하고 죽는다. */
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `작업 폴더의 위치는 42바이트까지다`() {
        fun settings(length: Int) = RemotionSettings(root, Path.of("/".padEnd(length, 'a')))
        settings(42)
        assertThrows(IllegalArgumentException::class.java) { settings(43) }
    }

    /** 링크를 따라가면 실행기가 고른 이 서버의 파일을 완성본으로 올린다. */
    @ParameterizedTest
    @ValueSource(strings = ["LINKED_VIDEO", "LINKED_FOLDER"])
    @DisabledOnOs(OS.WINDOWS, disabledReason = "링크를 만들려면 권한이 필요하다")
    fun `링크로 남긴 결과는 받지 않는다`(scenario: Scenario) {
        val failed = assertThrows(RenderFailedException::class.java) { engine().render(scenario) }
        assertTrue(failed.message!!.contains("일반 파일"), failed.message)
    }

    @Test
    fun `실행기를 시작하지 못하면 실패로 끝낸다`() {
        val settings = RemotionSettings(root, jobs, listOf(root.resolve("missing").toString()), minFreeBytes = 0)
        assertThrows(RenderFailedException::class.java) { engine(settings).render(Scenario.SUCCEED) }
    }

    /** 자손이 남았는지는 [AfterEach] 가 본다. */
    @Test
    fun `제한 시간을 넘기면 신호를 듣지 않는 프로세스와 자손까지 끝낸다`() {
        val settings = FakeRenderer.settings(root, timeout = Duration.ofSeconds(4))
        assertThrows(RenderTimeoutException::class.java) { engine(settings).render(Scenario.HANG) }
        assertTrue(FakeRenderer.childPid(root) != null)
    }

    @Test
    fun `성공해도 남긴 자손은 끝낸다`() {
        engine().render(Scenario.LEAVE_CHILD)
        assertTrue(FakeRenderer.childPid(root) != null)
    }

    @Test
    @EnabledOnOs(OS.LINUX, disabledReason = "/proc 으로 잰다")
    fun `자손이 쓰는 메모리까지 더해 한도를 넘기면 멈춘다`() {
        val settings = FakeRenderer.settings(root, memoryLimitBytes = 250L shl 20)
        assertThrows(RenderMemoryExceededException::class.java) { engine(settings).render(Scenario.EAT_MEMORY) }
        assertTrue(FakeRenderer.childPid(root) != null)
    }

    @Test
    fun `interrupt 가 걸리면 정리하고 그대로 던진다`() {
        val thrown = AtomicReference<Throwable>()
        val worker = Thread { runCatching { engine().render(Scenario.HANG) }.onFailure(thrown::set) }.apply { start() }
        eventually { FakeRenderer.childPid(root) != null }
        worker.interrupt()
        worker.join(20_000)
        assertInstanceOf(InterruptedException::class.java, thrown.get())
    }

    @Test
    fun `파일을 옮기는 동안 걸린 interrupt 도 그대로 던진다`() {
        val source = object : InputStream() {
            override fun read() = 0

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                Thread.currentThread().interrupt()
                return length
            }
        }
        engine().use(0) { workspace ->
            assertThrows(InterruptedException::class.java) { workspace.addInput("a.mp4", source) }
        }
    }

    @Test
    fun `자리가 날 때까지 다음 렌더를 시작하지 않는다`() {
        val engine = engine()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = CompletableFuture.runAsync {
            engine.use(0) {
                entered.countDown()
                release.await()
            }
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val second = CompletableFuture<Boolean>()
        val waiting = Thread { engine.use(0) { second.complete(first.isDone || release.count == 0L) } }.apply { start() }
        eventually { waiting.state == Thread.State.WAITING }
        assertEquals(1, jobs.listDirectoryEntries().size)

        val abandoned = AtomicReference<Throwable>()
        val interrupted = Thread { runCatching { engine.use(0) {} }.onFailure(abandoned::set) }.apply { start() }
        eventually { interrupted.state == Thread.State.WAITING }
        interrupted.interrupt()
        interrupted.join(10_000)
        assertInstanceOf(InterruptedException::class.java, abandoned.get())

        assertFalse(second.isDone)
        release.countDown()
        assertTrue(second.get(10, TimeUnit.SECONDS))
        waiting.join(10_000)
    }

    @Test
    fun `공간이 모자라면 시작하지 않는다`() {
        val disk = engine(FakeRenderer.settings(root, minFreeBytes = Long.MAX_VALUE))
        assertThrows(RenderDiskFullException::class.java) { disk.use(0) {} }
        val free = Files.getFileStore(root).usableSpace
        assertThrows(RenderDiskFullException::class.java) { engine().use(free / 2) {} }
        engine().use(0) {}
    }

    @ParameterizedTest
    @ValueSource(strings = ["../a.png", "a/b.png", "A.png", "-a.png", "a.png\n", "a", "a.b.png", ""])
    fun `작업 폴더를 벗어날 수 있는 이름은 받지 않는다`(name: String) {
        engine().use(0) { workspace ->
            assertThrows(IllegalArgumentException::class.java) { workspace.addInput(name, InputStream.nullInputStream()) }
        }
    }

    /** 이 JVM 이 죽으면 폴더가 남는다. 다른 프로세스가 쓰고 있을 수 있는 새 폴더는 두어야 한다. */
    @Test
    fun `오래 남은 작업 폴더만 링크를 따라가지 않고 지운다`() {
        val outside = root.resolve("outside").createDirectories().resolve("keep.txt").apply { writeText("남긴다") }
        val yesterday = FileTime.from(Instant.now() - Duration.ofHours(25))
        fun folder(name: String, old: Boolean) = jobs.resolve(name).createDirectories().also { folder ->
            folder.resolve("a.txt").writeText("a")
            if (old) Files.setLastModifiedTime(folder, yesterday)
        }
        val old = folder("render-old", old = false)
        if (!OS.WINDOWS.isCurrentOs) Files.createSymbolicLink(old.resolve("link"), outside.parent)
        Files.setLastModifiedTime(old, yesterday)
        val fresh = folder("render-new", old = false)
        folder("other", old = true)

        engine()
        assertEquals(setOf("render-new", "other"), jobs.listDirectoryEntries().map { it.name }.toSet())
        assertTrue(outside.exists())
        fresh.toFile().deleteRecursively()
    }

    private companion object {
        const val PLAN = """{"id":"plan-1","music":null,"effects":[]}"""
    }
}
