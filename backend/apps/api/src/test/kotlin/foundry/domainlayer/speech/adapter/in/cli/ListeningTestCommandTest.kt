package foundry.domainlayer.speech.adapter.`in`.cli

import foundry.domainlayer.speech.adapter.out.fake.FakeSpeech
import foundry.domainlayer.speech.domain.model.LISTENING_SCRIPTS
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name

class ListeningTestCommandTest {
    @TempDir
    lateinit var dir: Path

    private val speech = FakeSpeech()
    private val input get() = dir.resolve("voices")
    private val output get() = dir.resolve("result")

    private class Result(val code: Int, val out: String, val err: String)

    private fun run(vararg args: String): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runListeningTest(args.toList(), PrintStream(out, true, "UTF-8"), PrintStream(err, true, "UTF-8"), speech::generateWav)
        return Result(code, out.toString("UTF-8"), err.toString("UTF-8"))
    }

    private fun runInput(target: Path = output, seed: Int = 7) =
        run("--input", input.toString(), "--out", target.toString(), "--seed", seed.toString())

    /** 후보마다 소리가 다르고, 소리 앞뒤 부가 정보에 후보 이름이 적힌 파일. */
    private fun voices(vararg names: String) = names.forEachIndexed { index, name ->
        val folder = Files.createDirectories(input.resolve(name))
        LISTENING_SCRIPTS.forEach { Files.write(folder.resolve("${it.id}.wav"), tagged(name, index + 1)) }
    }

    private fun tagged(name: String, sound: Int): ByteArray {
        val wav = speech.generateWav("가").also { it[44] = sound.toByte() }
        val text = name.toByteArray().let { if (it.size % 2 == 0) it + 'x'.code.toByte() else it }
        // 홀수 길이라 채움 바이트가 붙는다
        val list = ByteBuffer.allocate(8 + text.size + 1).order(ByteOrder.LITTLE_ENDIAN)
            .put("LIST".toByteArray()).putInt(text.size).put(text).array()
        return wav.copyOf(36) + list + wav.copyOfRange(36, wav.size) + list
    }

    private fun answers(target: Path = output) = Files.readAllLines(target.resolve("answer-key-open-last/answer-key.md"))
        .filter { ".wav" in it }.associate { row -> row.split("|").let { it[1].trim() to it[2].trim() } }

    private fun orders(target: Path) = answers(target).entries.groupBy({ it.key.dropLast(6) }, { it.value }).values.toList()

    private fun assertRefused(reason: String, result: Result = runInput()) {
        assertEquals(1, result.code)
        assertTrue(reason in result.err, result.err)
        assertEquals("", result.out)
        assertFalse(Files.exists(output))
        assertEquals(emptyList<String>(), Files.list(dir).use { list -> list.map { it.name }.filter { it.startsWith(".listening-") }.toList() })
    }

    @Test
    fun `후보 이름은 정답표에만 있고 가린 파일의 소리는 정답표와 맞는다`() {
        val names = listOf("ElevenLabs", "typecast", "새벽 목소리")
        voices(*names.toTypedArray())
        val result = runInput()
        assertEquals(0, result.code, result.err)

        val files = Files.walk(output).use { list -> list.filter(Files::isRegularFile).toList() }
        assertEquals(3 * 3 + 2, files.size)
        val open = files.filter { it.parent.name != "answer-key-open-last" }
        for (name in names) {
            assertFalse(name in result.out + result.err)
            assertFalse(files.any { name in output.relativize(it).toString() })
            open.forEach { assertFalse(name in String(Files.readAllBytes(it)), it.name) }
        }
        val answers = answers()
        assertEquals(9, answers.size)
        answers.forEach { (file, name) ->
            val expected = speech.generateWav("가").also { it[44] = (names.indexOf(name) + 1).toByte() }
            assertArrayEquals(expected, Files.readAllBytes(output.resolve("listen/$file")))
        }
        val sheet = Files.readString(output.resolve("listen/listening-sheet.md"))
        LISTENING_SCRIPTS.forEach { assertTrue(it.text in sheet) }
        answers.keys.forEach { assertTrue("| $it | | | | |" in sheet) }
        assertTrue("영상에 넣지 않는다" in sheet)
    }

    @Test
    fun `입력이 없으면 무음 후보로 만들고 이야기는 30초에서 60초다`() {
        Files.createDirectory(output) // 빈 폴더는 써도 된다
        val result = run("--out", output.toString())
        assertEquals(0, result.code, result.err)
        assertEquals(setOf("fake-1", "fake-2", "fake-3"), answers().values.toSet())
        assertTrue("시드: " in Files.readString(output.resolve("answer-key-open-last/answer-key.md")))
        assertTrue(speech.durationMs(LISTENING_SCRIPTS.last().text) in 30_000..60_000)
    }

    @Test
    fun `같은 시드는 같은 결과를 만들고 대본마다 순서가 다르다`() {
        voices("one", "two", "three")
        val results = (1..20).map { seed -> dir.resolve("s$seed").also { assertEquals(0, runInput(it, seed).code) } }
        results.forEach { assertEquals(3, orders(it).distinct().size) }
        assertEquals(0, runInput(output, 1).code)
        assertEquals(answers(results[0]), answers())
        assertNotEquals(1, results.map(::answers).distinct().size)
    }

    @Test
    fun `후보가 둘이면 세 대본의 순서가 모두 같지는 않다`() {
        voices("one", "two")
        for (seed in 1..20) {
            val target = dir.resolve("s$seed")
            assertEquals(0, runInput(target, seed).code)
            assertEquals(2, orders(target).distinct().size)
        }
    }

    @Test
    fun `빠진 파일을 모두 알리고 아무것도 쓰지 않는다`() {
        voices("one", "two")
        Files.delete(input.resolve("one/it-terms.wav"))
        Files.delete(input.resolve("two/short-story.wav"))
        assertRefused("one/it-terms.wav, two/short-story.wav")
    }

    @Test
    fun `기존 파일은 덮어쓰지 않는다`() {
        voices("one", "two")
        Files.createDirectory(output)
        val mine = Files.writeString(output.resolve("memo.txt"), "점수")
        assertEquals(1, runInput().code)
        assertEquals("점수", Files.readString(mine))
        assertEquals(1, Files.list(output).use { it.count() })
        assertEquals(1, runInput(mine).code)
        assertEquals("점수", Files.readString(mine))
    }

    @Test
    fun `만드는 동안 출력 자리에 생긴 파일을 덮지 않는다`() {
        val err = ByteArrayOutputStream()
        val code = runListeningTest(listOf("--out", output.toString()), PrintStream(ByteArrayOutputStream()), PrintStream(err, true, "UTF-8")) {
            if (Files.notExists(output)) Files.writeString(output, "점수")
            speech.generateWav(it)
        }
        assertEquals(1, code)
        assertTrue("FileAlreadyExistsException" in err.toString("UTF-8"))
        assertEquals("점수", Files.readString(output))
        assertEquals(1, Files.list(dir).use { it.count() })
    }

    @Test
    fun `링크와 입력 폴더 안의 출력을 거절한다`() {
        voices("one", "two")
        val outside = Files.createDirectory(dir.resolve("outside"))
        val linkedOutput = Files.createSymbolicLink(dir.resolve("linked"), outside)
        assertEquals(1, runInput(linkedOutput).code)
        assertEquals(1, runInput(input.resolve("result")).code)
        assertEquals(1, runInput(input.resolve("one/result")).code)
        assertEquals(0, Files.list(outside).use { it.count() })

        val file = input.resolve("one/it-terms.wav")
        val moved = Files.move(file, dir.resolve("real.wav"))
        Files.createSymbolicLink(file, moved)
        assertRefused("링크가 아닌 파일")
        Files.delete(file)
        Files.move(moved, file)
        val folder = Files.createSymbolicLink(input.resolve("three"), input.resolve("one"))
        assertRefused("링크 불가")
        Files.delete(folder)
        assertEquals(0, runInput().code)
    }

    @Test
    fun `큰 파일과 읽을 수 없는 WAV 를 거절한다`() {
        voices("one", "two")
        val file = input.resolve("two/short-story.wav")
        val wav = Files.readAllBytes(file)
        RandomAccessFile(file.toFile(), "rw").use { it.setLength(32L * 1024 * 1024 + 1) }
        assertRefused("32MiB")
        val broken = listOf(
            "RIFF".toByteArray(), wav.copyOf(36), wav.copyOf(wav.size / 2),
            wav.copyOf().also { it[20] = 3 }, // 부동소수점 형식
            wav.copyOf().also { it[32] = 3 }, // 맞지 않는 frame 길이
            wav.copyOf().also { it[19] = -1 }, // 음수 fmt 길이
        )
        for (bytes in broken) {
            Files.write(file, bytes)
            assertRefused("two/short-story.wav")
        }
    }

    @Test
    fun `후보 수와 가릴 수 없는 이름을 거절한다`() {
        voices("one")
        assertRefused("2~8개")
        voices("terms")
        assertRefused("가릴 수 없습니다")
        input.resolve("terms").toFile().deleteRecursively()
        voices("a+b")
        assertRefused("후보 이름은")
        input.resolve("a+b").toFile().deleteRecursively()
        voices(*(2..8).map { "voice-$it" }.toTypedArray())
        assertEquals(0, runInput().code)
        output.toFile().deleteRecursively()
        voices("voice-9")
        assertRefused("2~8개")
    }

    @Test
    fun `잘못된 인자는 사용법을 알린다`() {
        val out = output.toString()
        for (args in listOf(
            listOf(), listOf("--out"), listOf("--out", out, "--seed", "x"), listOf("--out", out, "--input"),
            listOf("--out", out, "--out", out), listOf("--out", out, "--provider", "x"),
        )) {
            assertEquals(2, run(*args.toTypedArray()).code)
        }
        assertFalse(Files.exists(output))
    }
}
