package foundry.domainlayer.render.adapter.out.remotion

import foundry.domainlayer.asset.domain.model.ImportFormat
import foundry.domainlayer.asset.domain.model.ImportRules
import foundry.domainlayer.render.application.port.out.RenderEngine
import foundry.domainlayer.render.application.port.out.RenderWorkspace
import foundry.domainlayer.render.domain.model.RejectedStage
import foundry.domainlayer.render.domain.model.RenderDiskFullException
import foundry.domainlayer.render.domain.model.RenderException
import foundry.domainlayer.render.domain.model.RenderFailedException
import foundry.domainlayer.render.domain.model.RenderMemoryExceededException
import foundry.domainlayer.render.domain.model.RenderProblem
import foundry.domainlayer.render.domain.model.RenderProblemCode
import foundry.domainlayer.render.domain.model.RenderRejectedException
import foundry.domainlayer.render.domain.model.RenderTimeoutException
import foundry.domainlayer.render.domain.model.RenderedVideo
import foundry.domainlayer.render.domain.model.isRenderInputName
import foundry.global.error.kinds
import foundry.global.hash.sha256Hex
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.math.roundToLong

private const val PREFIX = "render-"

/** 대본 문구가 섞일 수 있어 애플리케이션 로그에 옮기지 않는다. 마지막 것만 남긴다. */
private const val FAILURE_LOG = "last-failure.log"
private const val REJECTED = 3
private const val DISK_PER_INPUT = 5
private const val MAX_JSON_BYTES = 1024L * 1024

/** 실행기는 몇십 KB 를 쓴다. 넘으면 정상이 아니므로 디스크를 채우기 전에 멈춘다. */
private const val MAX_OUTPUT_BYTES = 64L * 1024 * 1024
private const val KEPT_OUTPUT_BYTES = 1024 * 1024

/** 렌더 실행 구성이 파일 하나에 두는 한도와 같다. */
private const val MAX_VIDEO_BYTES = 2048L * 1024 * 1024
private val SHA256 = Regex("[0-9a-f]{64}")

/** 소리 계획이 받는 음량과 같다. */
private val VOICE_LUFS = -70..0

/** 렌더 하나의 제한 시간보다 훨씬 길어, 다른 프로세스가 쓰고 있는 폴더를 지우지 않는다. */
private val ABANDONED_AFTER: Duration = Duration.ofHours(24)

/**
 * `workers/render` 의 실행기를 하위 프로세스로 돌린다. 폴더와 종료 코드의 약속은 `docs/media-and-publication.md` 에 있다.
 *
 * [RemotionSettings.concurrency] 는 이 객체를 나눠 쓸 때만 지켜진다.
 *
 * @param pollInterval 메모리를 재고 자손을 기억하는 간격
 * @param stopGrace 멈추라고 한 뒤 강제로 끝내기까지 기다리는 시간
 */
class RemotionEngine(
    private val settings: RemotionSettings,
    private val pollInterval: Duration = Duration.ofSeconds(1),
    private val stopGrace: Duration = Duration.ofSeconds(5),
) : RenderEngine {
    private val log = LoggerFactory.getLogger(javaClass)
    private val json = JsonMapper.builder().build()
    private val slots = Semaphore(settings.concurrency, true)

    init {
        Files.createDirectories(settings.workRoot, *ownerOnly("rwx------"))
        settings.workRoot.listDirectoryEntries("$PREFIX*").filter(::isAbandoned).forEach(::delete)
        if (!ProcessTree.memoryReadable) log.warn("/proc 이 없어 렌더의 메모리를 제한하지 않습니다")
    }

    override fun <T> use(inputBytes: Long, work: (RenderWorkspace) -> T): T {
        slots.acquire()
        try {
            val directory = onDisk {
                val free = Files.getFileStore(settings.workRoot).usableSpace
                val needed = maxOf(settings.minFreeBytes, inputBytes * DISK_PER_INPUT)
                if (free < needed) throw RenderDiskFullException("렌더에 ${needed}바이트가 필요하지만 ${free}바이트만 비어 있습니다")
                createDirectory()
            }
            val workspace = Workspace(directory)
            try {
                return work(workspace)
            } catch (failure: RenderException) {
                // 입력을 바꿔 다시 만든 거절은 남기지 않는다. 앞 작업의 원인을 지운다
                if (failure === workspace.failure) workspace.keepCause(failure)
                throw failure
            } finally {
                delete(directory)
            }
        } finally {
            slots.release()
        }
    }

    /** [Files.createTempDirectory] 의 이름은 길어 Chromium 의 소켓 경로 한도([RemotionSettings])를 넘기 쉽다. */
    private fun createDirectory(): Path {
        val directory = settings.workRoot.resolve(PREFIX + UUID.randomUUID().toString().take(8))
        return Files.createDirectory(directory, *ownerOnly("rwx------"))
    }

    /** Windows 에서는 부모 폴더의 권한을 물려받는다. */
    private fun ownerOnly(permissions: String): Array<FileAttribute<*>> =
        if ("posix" !in settings.workRoot.fileSystem.supportedFileAttributeViews()) emptyArray()
        else arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)))

    private fun isAbandoned(path: Path): Boolean = try {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        attributes.isDirectory && attributes.lastModifiedTime().toInstant() < Instant.now() - ABANDONED_AFTER
    } catch (_: IOException) {
        // 다른 프로세스가 먼저 지웠다
        false
    }

    /** 링크는 따라가지 않고 링크만 지운다. 남은 폴더는 다음에 시작할 때 지우므로 결과를 버리지 않는다. */
    @OptIn(ExperimentalPathApi::class)
    private fun delete(directory: Path) = try {
        directory.deleteRecursively()
    } catch (failure: IOException) {
        log.warn("작업 폴더를 지우지 못했습니다: {} cause={}", directory.fileName, failure.kinds())
    }

    private inline fun <T> onDisk(write: () -> T): T = try {
        write()
    } catch (failure: IOException) {
        throw RenderDiskFullException("작업 폴더에 쓰지 못했습니다", failure)
    }

    private inner class Workspace(private val directory: Path) : RenderWorkspace {
        private val input = directory.resolve("input")
        private val out = directory.resolve("out")
        private val temp = directory.resolve("tmp")
        private val video = out.resolve("video.mp4")
        private val existing = directory.resolve("existing.mp4")
        private val output = directory.resolve("render.log")
        private var existingSha256: String? = null

        /** 마지막으로 실행기가 끝내지 못한 이유. */
        var failure: RenderException? = null
            private set

        init {
            onDisk { listOf(input, out, temp).forEach(Files::createDirectory) }
        }

        override fun addInput(name: String, source: InputStream) {
            require(isRenderInputName(name)) { "입력 파일의 이름이 올바르지 않습니다" }
            copy(source, input.resolve(name))
        }

        override fun addExisting(source: InputStream) {
            onDisk { Files.deleteIfExists(existing) }
            existingSha256 = copy(source, existing)
        }

        override fun measureVoices(timelineJson: String): Int? = noting {
            execute(timelineJson, null, "--voices")
            val lufs = parse(readJson("voices.json")).path("narrationLufs")
            trust(lufs.isNull || (lufs.isIntegralNumber && lufs.intValue(1) in VOICE_LUFS), "목소리의 음량")
            if (lufs.isNull) null else lufs.intValue()
        }

        override fun render(timelineJson: String, soundPlanJson: String?): RenderedVideo {
            val soundPlanId = soundPlanJson?.let(::soundPlanIdOf)
            // 다음 렌더는 다른 입력일 수 있어 넣은 완성본을 이어 쓰지 않는다
            val expected = existingSha256.also { existingSha256 = null }
            if (expected == null) onDisk { Files.deleteIfExists(existing) }
            return noting {
                execute(timelineJson, soundPlanJson, "--tabs", settings.tabs.toString())
                inspect(sha256Hex(timelineJson.toByteArray()), soundPlanId, expected)
            }
        }

        /** 실행기를 한 번 돌린다. 앞 실행의 결과와 입력이 섞이지 않게 먼저 지운다. */
        @OptIn(ExperimentalPathApi::class)
        private fun execute(timelineJson: String, soundPlanJson: String?, vararg options: String) {
            onDisk {
                out.deleteRecursively()
                Files.createDirectory(out)
                rewrite("timeline.json", timelineJson)
                rewrite("sound-plan.json", soundPlanJson)
            }
            val exitCode = run(options)
            if (exitCode == REJECTED) throw rejection()
            if (exitCode != 0) throw RenderFailedException("렌더가 종료 코드 ${exitCode}로 끝났습니다")
        }

        /** [text] 가 null 이면 지우기만 한다. */
        private fun rewrite(name: String, text: String?) {
            val file = directory.resolve(name)
            Files.deleteIfExists(file)
            text?.let { Files.writeString(file, it, CREATE_NEW, WRITE) }
        }

        private inline fun <T> noting(work: () -> T): T = try {
            work()
        } catch (failed: RenderException) {
            failure = failed
            throw failed
        }

        override fun open(): InputStream = readingResult { Files.newInputStream(video, NOFOLLOW_LINKS) }

        /** 폴더와 함께 지우면 원인을 찾을 수 없다. 거절은 이유를, 나머지는 실행기의 출력을 남긴다. 남기지 못해도 원래의 실패를 알린다. */
        fun keepCause(failure: RenderException) {
            try {
                val tail = if (failure is RenderRejectedException) "${failure.reason}\n".toByteArray() else Files.newByteChannel(output, READ, NOFOLLOW_LINKS).use { channel ->
                    channel.position(maxOf(0, channel.size() - KEPT_OUTPUT_BYTES))
                    Channels.newInputStream(channel).readNBytes(KEPT_OUTPUT_BYTES)
                }
                val kept = settings.workRoot.resolve(FAILURE_LOG)
                Files.deleteIfExists(kept)
                Files.newByteChannel(kept, setOf(CREATE_NEW, WRITE), *ownerOnly("rw-------")).use { it.write(ByteBuffer.wrap(tail)) }
                log.warn("렌더가 실패했습니다: {} 이유는 {} 에 있습니다", failure.message, FAILURE_LOG)
            } catch (unsaved: IOException) {
                log.warn("렌더가 실패했습니다: {} 이유를 남기지 못했습니다 cause={}", failure.message, unsaved.kinds())
            }
        }

        /** 512MiB 까지 오므로 메모리에 올리지 않고, 소켓 읽기가 interrupt 를 보지 않아 조각마다 확인한다. */
        private fun copy(source: InputStream, target: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            onDisk { Files.newOutputStream(target, CREATE_NEW, WRITE) }.use { file ->
                while (true) {
                    if (Thread.interrupted()) throw InterruptedException("작업 폴더로 옮기는 중에 중단됐습니다")
                    val count = source.read(buffer)
                    if (count < 0) return HexFormat.of().formatHex(digest.digest())
                    digest.update(buffer, 0, count)
                    onDisk { file.write(buffer, 0, count) }
                }
            }
        }

        private fun soundPlanIdOf(soundPlanJson: String): String = try {
            json.readTree(soundPlanJson).path("id").stringValue(null)
        } catch (_: JacksonException) {
            null
        } ?: throw RenderRejectedException(
            RejectedStage.INPUT, "소리 계획에 ID 가 없습니다", listOf(RenderProblem(RenderProblemCode.TIMELINE_INVALID)),
        )

        /** 끝나면 성공이든 아니든 [ProcessTree] 가 본 프로세스를 남기지 않는다. */
        private fun run(options: Array<out String>): Int {
            val process = start(options)
            val tree = ProcessTree(process)
            val startedAt = System.nanoTime()
            try {
                while (true) {
                    val remaining = settings.timeout.toNanos() - (System.nanoTime() - startedAt)
                    if (remaining <= 0) throw RenderTimeoutException(settings.timeout)
                    if (process.waitFor(minOf(remaining, pollInterval.toNanos()), TimeUnit.NANOSECONDS)) return process.exitValue()
                    tree.refresh()
                    if (output.fileSize() > MAX_OUTPUT_BYTES) throw RenderFailedException("렌더의 출력이 너무 많습니다")
                    if (ProcessTree.memoryReadable && tree.memoryBytes() > settings.memoryLimitBytes) {
                        throw RenderMemoryExceededException(settings.memoryLimitBytes)
                    }
                }
            } finally {
                tree.stop(stopGrace)
            }
        }

        /**
         * 이 프로세스의 환경변수에는 DB 와 저장소의 비밀값이 있어 필요한 것만 넘긴다.
         * stdin 은 열어 둔다. 이 프로세스가 강제로 죽으면 닫히고, 실행기는 그것을 보고 스스로 끝난다.
         */
        private fun start(options: Array<out String>): Process {
            val command = settings.command + directory.toString() + options
            val builder = ProcessBuilder(command).directory(settings.workerDir.toFile())
                .redirectErrorStream(true).redirectOutput(output.toFile())
            builder.environment().apply {
                clear()
                put("PATH", System.getenv("PATH").orEmpty())
                put("HOME", temp.toString())
                put("TMPDIR", temp.toString())
                put("NODE_ENV", "production")
                settings.browserExecutable?.let { put("REMOTION_BROWSER_EXECUTABLE", it.toString()) }
            }
            return try {
                builder.start()
            } catch (failure: IOException) {
                throw RenderFailedException("렌더 실행기를 시작하지 못했습니다", failure)
            }
        }

        private fun rejection(): RenderRejectedException {
            val failure = parse(readJson("failure.json"))
            val stage = RejectedStage.entries.find { it.name == failure.path("stage").stringValue(null) }
            val reason = failure.path("reason").stringValue(null)
            val problems = failure.path("problems").values().map(::problemOf)
            trust(stage != null && reason != null && problems.isNotEmpty(), "거절 이유")
            return RenderRejectedException(stage!!, reason!!, problems)
        }

        private fun problemOf(node: JsonNode): RenderProblem {
            val code = RenderProblemCode.entries.find { it.name == node.path("code").stringValue(null) }
            val sceneNo = node.path("sceneNo")
            val shortLu = node.path("shortLu")
            trust(code != null && (sceneNo.isMissingNode || sceneNo.intValue(0) > 0), "거절 이유")
            trust(shortLu.isMissingNode || shortLu.doubleValue(0.0) > 0, "거절 이유")
            return RenderProblem(
                code!!, if (sceneNo.isMissingNode) null else sceneNo.intValue(), if (shortLu.isMissingNode) null else shortLu.doubleValue(),
            )
        }

        /** 잘못된 입력에 뚫린 실행기가 다른 파일을 가리키거나 기록을 꾸밀 수 있어 결과를 직접 확인한다. */
        private fun inspect(sentSha256: String, soundPlanId: String?, existingSha256: String?): RenderedVideo {
            val recordJson = readJson("video.json")
            val record = parse(recordJson)
            val sizeBytes = sizeOf(video, MAX_VIDEO_BYTES)
            val sha256 = hashVideo()
            trust(record.path("sha256").stringValue(null) == sha256, "영상의 해시")
            trust(record.path("bytes").longValue(-1) == sizeBytes, "영상의 크기")
            trust(existingSha256 == null || existingSha256 == sha256, "검사만 하기로 한 영상")
            // 소리 계획을 적용하면 타임라인이 바뀌어 보낸 것의 해시와 다르다
            val timelineSha256 = record.path("timelineSha256").stringValue(null).orEmpty()
            trust(if (soundPlanId == null) timelineSha256 == sentSha256 else SHA256.matches(timelineSha256), "타임라인의 해시")
            trust(record.path("soundPlanId").stringValue(null) == soundPlanId, "소리 계획의 ID")
            trust(record.path("checks").path("loudnessLufs").isNumber, "음량. 소리가 없습니다")
            val durationMs = record.path("durationSeconds").doubleValue(0.0).times(1_000)
            trust(durationMs >= 1 && durationMs <= Int.MAX_VALUE, "영상의 길이")
            return RenderedVideo(sha256, sizeBytes, durationMs.roundToLong().toInt(), timelineSha256, recordJson)
        }

        private fun hashVideo(): String = readingResult {
            open().use { source ->
                val digest = MessageDigest.getInstance("SHA-256")
                val head = source.readNBytes(ImportRules.HEAD_BYTES)
                trust(ImportFormat.MP4.matches(head), "영상의 형식")
                digest.update(head)
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
                HexFormat.of().formatHex(digest.digest())
            }
        }

        private fun readJson(name: String): String = readingResult {
            val file = out.resolve(name)
            sizeOf(file, MAX_JSON_BYTES)
            Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readAllBytes().decodeToString() }
        }

        private fun sizeOf(file: Path, maxBytes: Long): Long = readingResult {
            val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            trust(Files.isDirectory(out, NOFOLLOW_LINKS) && attributes.isRegularFile, "일반 파일이 아닌 결과")
            attributes.size().also { trust(it in 1..maxBytes, "결과 파일의 크기") }
        }
    }

    private fun parse(text: String): JsonNode = try {
        json.readTree(text)
    } catch (_: JacksonException) {
        // 원인 예외의 메시지에 본문이 섞인다
        throw RenderFailedException("렌더의 기록을 읽지 못했습니다")
    }

    private inline fun <T> readingResult(read: () -> T): T = try {
        read()
    } catch (failure: IOException) {
        throw RenderFailedException("렌더의 결과 파일을 읽지 못했습니다", failure)
    }

    private fun trust(valid: Boolean, what: String) {
        if (!valid) throw RenderFailedException("렌더의 결과를 믿을 수 없습니다: $what")
    }
}
