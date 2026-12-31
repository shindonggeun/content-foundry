package foundry.domainlayer.speech.adapter.`in`.cli

import foundry.domainlayer.speech.application.service.ListeningTest
import foundry.domainlayer.speech.application.service.ListeningTestException
import foundry.domainlayer.speech.application.service.blindWav
import foundry.domainlayer.speech.domain.model.LISTENING_SCRIPTS
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.SecureRandom
import java.text.Normalizer
import kotlin.io.path.name
import kotlin.system.exitProcess

private const val MAX_WAV_BYTES = 32 * 1024 * 1024

private val USAGE = """
    이름을 가린 음성 청취 시험을 만든다. 네트워크, DB, 공급사를 쓰지 않는다.

      java -jar api.jar speech-listening-test --out <새 폴더> [--input <음성 폴더>] [--seed <정수>]

    --input 이 없으면 무음으로 도구만 확인한다. 폴더 형식은 docs/speech-listening-test.md 에 있다.
""".trimIndent()

/** Spring 을 띄우지 않고 실행한 뒤 프로세스를 끝낸다. [fakeWav] 는 조립 코드가 넘긴다. */
fun listeningTestMain(args: List<String>, fakeWav: (String) -> ByteArray): Nothing =
    exitProcess(runListeningTest(args, System.out.forKorean(), System.err.forKorean(), fakeWav))

/** LANG 이 없는 컨테이너에서도 한글이 `?` 로 바뀌지 않게 한다. */
private fun PrintStream.forKorean() =
    if (charset().newEncoder().canEncode('가')) this else PrintStream(this, true, Charsets.UTF_8)

/** 종료 코드: 0 성공, 1 실패, 2 잘못된 인자. 후보 이름이 필요한 오류는 [err] 에만 쓴다. */
fun runListeningTest(args: List<String>, out: PrintStream, err: PrintStream, fakeWav: (String) -> ByteArray): Int {
    val options = args.chunked(2).associate { it.first() to it.getOrNull(1) }
    val seed = if ("--seed" in options) options["--seed"]?.toLongOrNull() else SecureRandom().nextLong()
    val target = options["--out"]?.let(::pathOrNull)
    val input = options["--input"]?.let(::pathOrNull)
    val valid = options.size * 2 == args.size && (options.keys - setOf("--out", "--input", "--seed")).isEmpty()
    if (!valid || seed == null || target == null || ("--input" in options && input == null)) {
        err.println(USAGE)
        return 2
    }
    return try {
        val folders = input?.let(::candidateFolders)
        val test = ListeningTest(folders?.keys ?: listOf("fake-1", "fake-2", "fake-3"), seed)
        write(test, target, input) { sample ->
            if (folders == null) {
                fakeWav(LISTENING_SCRIPTS.first { it.id == sample.scriptId }.text)
            } else {
                read(folders.getValue(sample.candidate).resolve("${sample.scriptId}.wav"))
            }
        }
        if (input == null) out.println("무음으로 만들었습니다. 도구 확인용이며 음질은 비교할 수 없습니다.")
        out.println("만들었습니다. 출력 폴더의 listen/listening-sheet.md 를 열고 점수를 적으세요.")
        out.println("정답표는 점수를 모두 적은 뒤 answer-key-open-last 폴더에서 여세요.")
        0
    } catch (e: ListeningTestException) {
        err.println(e.message)
        1
    } catch (e: IOException) {
        err.println("파일을 읽거나 쓰지 못했습니다(${e.javaClass.simpleName}).")
        1
    }
}

private fun pathOrNull(value: String): Path? = try {
    value.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }
} catch (_: InvalidPathException) {
    null
}

/** 후보 이름과 폴더. 세 대본이 모두 있는지 먼저 확인해 빠진 것을 한 번에 알린다. */
private fun candidateFolders(input: Path): Map<String, Path> {
    if (!Files.isDirectory(input, NOFOLLOW_LINKS)) throw ListeningTestException("입력은 링크가 아닌 폴더여야 합니다.")
    // .DS_Store 같은 숨김 파일은 후보가 아니다
    val entries = Files.list(input).use { list -> list.filter { !it.name.startsWith(".") }.toList() }
    entries.firstOrNull { !Files.isDirectory(it, NOFOLLOW_LINKS) }?.let {
        throw ListeningTestException("입력 폴더에는 후보 폴더만 둘 수 있습니다(링크 불가): ${it.name}")
    }
    // macOS 는 한글 폴더 이름의 자모를 풀어서 돌려준다
    val folders = entries.associateBy { Normalizer.normalize(it.name, Normalizer.Form.NFC) }
    if (folders.size != entries.size) throw ListeningTestException("같은 이름의 후보 폴더가 있습니다.")
    val missing = folders.toSortedMap().flatMap { (name, folder) ->
        LISTENING_SCRIPTS.map { "${it.id}.wav" }.filter { Files.notExists(folder.resolve(it), NOFOLLOW_LINKS) }.map { "$name/$it" }
    }
    if (missing.isNotEmpty()) throw ListeningTestException("빠진 파일이 있습니다: ${missing.joinToString()}")
    return folders
}

private fun read(file: Path): ByteArray {
    val label = "${file.parent.name}/${file.name}"
    if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw ListeningTestException("링크가 아닌 파일이어야 합니다: $label")
    val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_WAV_BYTES + 1) }
    if (bytes.size > MAX_WAV_BYTES) throw ListeningTestException("파일이 32MiB 를 넘습니다: $label")
    return try {
        blindWav(bytes)
    } catch (e: ListeningTestException) {
        throw ListeningTestException("${e.message} ($label)")
    }
}

/** 옆 임시 폴더에 모두 만든 뒤 이름을 바꾼다. 중간에 실패하면 출력 폴더에 아무것도 남지 않는다. */
private fun write(test: ListeningTest, target: Path, input: Path?, wav: (ListeningTest.Sample) -> ByteArray) {
    val parent = target.parent?.takeIf { Files.isDirectory(it) } ?: throw ListeningTestException("출력 폴더의 상위 폴더가 없습니다.")
    if (input != null && parent.toRealPath().resolve(target.name).startsWith(input.toRealPath())) {
        throw ListeningTestException("출력은 입력 폴더 밖에 두세요.")
    }
    val empty = Files.isDirectory(target, NOFOLLOW_LINKS) && Files.list(target).use { it.findAny().isEmpty }
    if (!empty && !Files.notExists(target, NOFOLLOW_LINKS)) {
        throw ListeningTestException("출력은 새 폴더나 빈 폴더여야 합니다. 기존 파일은 덮어쓰지 않습니다.")
    }
    val staged = Files.createTempDirectory(parent, ".listening-")
    try {
        val listen = Files.createDirectory(staged.resolve("listen"))
        test.samples.forEach { Files.write(listen.resolve(it.fileName), wav(it)) }
        Files.writeString(listen.resolve("listening-sheet.md"), test.sheet)
        val key = Files.createDirectory(staged.resolve("answer-key-open-last"))
        Files.writeString(key.resolve("answer-key.md"), test.answerKey)
        // 처음에 없던 자리에 그 사이 무언가 생겼으면 덮지 않고 실패한다. 빈 폴더였다면 파일이 생겼을 때 실패한다
        if (empty) Files.move(staged, target, REPLACE_EXISTING) else Files.move(staged, target)
    } finally {
        staged.toFile().deleteRecursively()
    }
}
