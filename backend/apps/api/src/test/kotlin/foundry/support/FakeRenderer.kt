package foundry.support

import foundry.domainlayer.render.adapter.out.remotion.RemotionSettings
import foundry.global.hash.sha256Hex
import tools.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Duration
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * `workers/render` 실행기를 대신하는 독립된 JVM. 타임라인의 `scenario` 로 동작을 고른다. 없으면 성공한다.
 * 목소리의 음량은 [VOICE_LUFS] 라고 답한다. 인코딩은 할 때마다 다른 바이트를 만들고, `existing.mp4` 가 있으면 그대로 옮긴다.
 */
object FakeRenderer {
    const val VOICE_LUFS = -18

    enum class Scenario {
        SUCCEED, REJECT_INPUT, REJECT_CHECK, REJECT_UNKNOWN, REJECT_UNKNOWN_CODE, REJECT_NO_CODE, REJECT_BAD_SCENE,
        REJECT_ZERO_SCENE, REJECT_NULL_SCENE, REJECT_ZERO_SHORT, REJECT_BAD_SHORT, CRASH,

        /** 끝낼 때 정리하지 않는 자손을 띄우고, 멈추라는 신호도 듣지 않는다. */
        HANG,

        /** 자손이 메모리를 쓴다. */
        EAT_MEMORY,

        /** 자손을 남기고 성공으로 끝난다. */
        LEAVE_CHILD,
        WRONG_HASH, WRONG_SIZE, WRONG_TIMELINE, WRONG_SOUND_PLAN, SILENT, EMPTY_VIDEO, NOT_MP4, LINKED_VIDEO, LINKED_FOLDER,
        NO_RECORD, BROKEN_RECORD, HUGE_RECORD, REENCODE_EXISTING,

        /** 목소리의 음량만 다르게 답한다. */
        NO_VOICE, LOUD_VOICE, FRACTIONAL_VOICE, TEXT_VOICE,
    }

    fun settings(
        workRoot: Path, timeout: Duration = Duration.ofMinutes(1), memoryLimitBytes: Long = 4L shl 30,
        minFreeBytes: Long = 0, browser: Path? = null,
    ) = RemotionSettings(
        workerDir = workRoot.toAbsolutePath(), workRoot = workRoot.resolve("jobs").toAbsolutePath(), command = command(),
        browserExecutable = browser, timeout = timeout, memoryLimitBytes = memoryLimitBytes, tabs = 2,
        minFreeBytes = minFreeBytes,
    )

    /** 기록의 [inputs] 를 `이름:해시` 로 적은 것. */
    fun inputFiles(inputs: JsonNode): List<String> = inputs.values().map { "${it["file"].stringValue()}:${it["sha256"].stringValue()}" }

    /** 띄운 자손의 pid. 작업 폴더는 지워지므로 그 밖에 적는다. */
    fun childPid(workRoot: Path): Long? = pidIn(workRoot.resolve("child-pid"))

    /** 마지막으로 실행한 실행기의 pid. */
    fun rendererPid(workRoot: Path): Long? = pidIn(workRoot.resolve("renderer-pid"))

    private fun pidIn(file: Path) = file.takeIf { it.exists() }?.readText()?.toLongOrNull()

    private fun writePid(file: Path, pid: Long) {
        val draft = file.resolveSibling("${file.fileName}.tmp").apply { writeText(pid.toString()) }
        Files.move(draft, file, REPLACE_EXISTING)
    }

    private fun command(vararg more: String) = listOf(
        ProcessHandle.current().info().command().get(), "-XX:TieredStopAtLevel=1", "-cp", System.getProperty("java.class.path"),
        FakeRenderer::class.java.name, *more,
    )

    @JvmStatic
    fun main(args: Array<String>) {
        when (args[0]) {
            "sleep" -> Thread.sleep(120_000)
            "eat" -> {
                val eaten = ByteArray(300 shl 20) { 1 }
                Thread.sleep(120_000)
                println(eaten.size)
            }
            else -> render(Path.of(args[0]), args.drop(1))
        }
    }

    private fun render(job: Path, options: List<String>) {
        writePid(job.parent.parent.resolve("renderer-pid"), ProcessHandle.current().pid())
        val timeline = job.resolve("timeline.json").readBytes()
        val scenario = Regex("\"scenario\":\"(\\w+)\"").find(timeline.decodeToString())
            ?.let { Scenario.valueOf(it.groupValues[1]) } ?: Scenario.SUCCEED
        val out = job.resolve("out")
        when (scenario) {
            Scenario.REJECT_INPUT -> reject(out, "INPUT")
            Scenario.REJECT_CHECK -> reject(out, "CHECK", """[{"code":"VOICE_UNDER_MUSIC","sceneNo":2,"shortLu":0.1},{"code":"VIDEO_SILENT"}]""")
            Scenario.REJECT_UNKNOWN_CODE -> reject(out, "INPUT", """[{"code":"OTHER"}]""")
            Scenario.REJECT_NO_CODE -> reject(out, "INPUT", "[]")
            Scenario.REJECT_BAD_SCENE -> reject(out, "INPUT", """[{"code":"CAPTION_OVERFLOW","sceneNo":"둘"}]""")
            Scenario.REJECT_ZERO_SCENE -> reject(out, "INPUT", """[{"code":"CAPTION_OVERFLOW","sceneNo":0}]""")
            Scenario.REJECT_NULL_SCENE -> reject(out, "INPUT", """[{"code":"CAPTION_OVERFLOW","sceneNo":null}]""")
            Scenario.REJECT_ZERO_SHORT -> reject(out, "INPUT", """[{"code":"VOICE_UNDER_MUSIC","shortLu":0}]""")
            Scenario.REJECT_BAD_SHORT -> reject(out, "INPUT", """[{"code":"VOICE_UNDER_MUSIC","shortLu":"0.1"}]""")
            Scenario.REJECT_UNKNOWN -> reject(out, "OTHER")
            Scenario.CRASH -> {
                System.out.write(("출력\n".repeat(200_000) + "실행기가 죽었습니다\n").toByteArray())
                System.out.flush()
                Runtime.getRuntime().halt(7)
            }
            Scenario.HANG -> {
                Runtime.getRuntime().addShutdownHook(Thread { Thread.sleep(120_000) })
                startChild(job, "sleep")
                Thread.sleep(120_000)
            }
            Scenario.EAT_MEMORY -> {
                startChild(job, "eat")
                Thread.sleep(120_000)
            }
            // 실행기가 자손을 볼 때까지 기다린다
            Scenario.LEAVE_CHILD -> startChild(job, "sleep").also { Thread.sleep(1_000) }
            else -> Unit
        }
        if (options == listOf("--voices")) answerVoices(out, scenario) else succeed(job, out, timeline, scenario, options)
        // 정리하지 않은 자손이 있어도 바로 끝난다
        Runtime.getRuntime().halt(0)
    }

    private fun startChild(job: Path, mode: String) {
        val child = ProcessBuilder(command(mode)).inheritIO().start()
        writePid(job.parent.parent.resolve("child-pid"), child.pid())
    }

    private fun answerVoices(out: Path, scenario: Scenario) {
        val lufs = when (scenario) {
            Scenario.NO_VOICE -> "null"
            Scenario.LOUD_VOICE -> "1"
            Scenario.FRACTIONAL_VOICE -> "-18.5"
            Scenario.TEXT_VOICE -> "\"-18\""
            else -> "$VOICE_LUFS"
        }
        out.resolve("voices.json").writeText("""{"narrationLufs":$lufs}""")
    }

    private fun reject(out: Path, stage: String, problems: String = """[{"code":"CAPTION_OVERFLOW","sceneNo":3}]""") {
        out.resolve("failure.json").writeText("""{"stage":"$stage","reason":"자막이 화면을 벗어납니다","problems":$problems}""")
        Runtime.getRuntime().halt(3)
    }

    private fun succeed(job: Path, out: Path, timeline: ByteArray, scenario: Scenario, options: List<String>) {
        val existing = job.resolve("existing.mp4").takeIf { it.exists() && scenario != Scenario.REENCODE_EXISTING }
        val bytes = when (scenario) {
            Scenario.EMPTY_VIDEO -> ByteArray(0)
            Scenario.NOT_MP4 -> "이것은 영상이 아니다".toByteArray()
            else -> existing?.readBytes() ?: "\u0000\u0000\u0000\u0018ftypisom${UUID.randomUUID()}".toByteArray()
        }
        val video = out.resolve("video.mp4")
        if (scenario == Scenario.LINKED_VIDEO) {
            Files.createSymbolicLink(video, job.resolve("tmp/elsewhere.mp4").also { it.writeBytes(bytes) })
        } else {
            video.writeBytes(bytes)
        }
        val soundPlan = job.resolve("sound-plan.json").takeIf { it.exists() }?.readBytes()
        val soundPlanId = soundPlan?.let { Regex("\"id\":\"([^\"]+)\"").find(it.decodeToString())?.groupValues?.get(1) }
        val inputs = Files.list(job.resolve("input")).use { files ->
            // 실제 실행기는 타임라인의 ID 를 적는다. 앱은 파일의 이름을 그 ID 로 짓는다
            files.sorted().map {
                """{"id":"${it.nameWithoutExtension}","file":"${it.fileName}","sha256":"${sha256Hex(it.readBytes())}"}"""
            }.toList()
        }
        val record = """
            {
              "timelineSha256": "${if (scenario == Scenario.WRONG_TIMELINE) "0".repeat(63) else sha256Hex(timeline + (soundPlan ?: ByteArray(0)))}",
              "sha256": "${if (scenario == Scenario.WRONG_HASH) "0".repeat(64) else sha256Hex(bytes)}",
              "bytes": ${bytes.size + if (scenario == Scenario.WRONG_SIZE) 1 else 0},
              "durationSeconds": 1.2345,
              ${soundPlanId?.let { "\"soundPlanId\": \"${if (scenario == Scenario.WRONG_SOUND_PLAN) "other" else it}\"," }.orEmpty()}
              "checks": {"loudnessLufs": ${if (scenario == Scenario.SILENT) null else -14.2}, "longestSilenceMs": 100},
              "encoded": ${existing == null},
              "options": "${options.joinToString(" ")}",
              "inputs": $inputs,
              "environment": {${System.getenv().entries.joinToString { (key, value) -> "\"$key\": \"${value.replace("\\", "/")}\"" }}}
            }
        """.trimIndent()
        when (scenario) {
            Scenario.NO_RECORD -> return
            Scenario.BROKEN_RECORD -> out.resolve("video.json").writeText("{")
            Scenario.HUGE_RECORD -> out.resolve("video.json").writeText(record + " ".repeat(1 shl 20))
            else -> out.resolve("video.json").writeText(record)
        }
        if (scenario == Scenario.LINKED_FOLDER) {
            Files.move(out, job.resolve("tmp/out"))
            Files.createSymbolicLink(out, job.resolve("tmp/out"))
        }
    }
}
