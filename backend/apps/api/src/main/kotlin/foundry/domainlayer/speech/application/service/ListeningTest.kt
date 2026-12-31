package foundry.domainlayer.speech.application.service

import foundry.domainlayer.speech.domain.model.LISTENING_SCRIPTS
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

class ListeningTestException(message: String) : RuntimeException(message)

/** 후보 이름을 가린 청취 시험 한 벌. 후보 이름은 [answerKey] 에만 들어간다. 순위는 정하지 않는다. */
class ListeningTest(candidates: Collection<String>, private val seed: Long) {
    class Sample(val scriptId: String, val candidate: String, val fileName: String)

    val samples: List<Sample>

    init {
        if (candidates.size !in 2..8) throw ListeningTestException("후보는 2~8개여야 합니다. 지금은 ${candidates.size}개입니다.")
        candidates.firstOrNull { !NAME.matches(it) }?.let {
            throw ListeningTestException("후보 이름은 한글, 영문, 숫자로 시작하고 공백과 . _ - 만 섞어 64자까지 쓸 수 있습니다: $it")
        }
        // 폴더를 읽은 순서가 달라도 시드가 같으면 결과가 같다
        val sorted = candidates.sorted()
        val random = Random(seed)
        // 한 대본에서 알아챈 문자가 다른 대본의 답이 되지 않게 한다. 후보가 둘이면 나올 수 있는 순서도 둘뿐이다
        val different = if (sorted.size == 2) 2 else LISTENING_SCRIPTS.size
        val orders = generateSequence { LISTENING_SCRIPTS.map { sorted.shuffled(random) } }.first { it.distinct().size == different }
        samples = LISTENING_SCRIPTS.zip(orders).flatMap { (script, order) ->
            order.mapIndexed { index, candidate -> Sample(script.id, candidate, "${script.id}-${'A' + index}.wav") }
        }
    }

    val sheet: String = buildString {
        appendLine("# 음성 청취표\n")
        appendLine("- 정답표는 점수를 모두 적은 뒤에 연다. 같은 문자라도 대본이 다르면 다른 후보일 수 있다.")
        appendLine("- 점수는 1(나쁨)~5(좋음)로 적는다. 끊김은 끊기거나 튀는 곳이 없을수록 높다.")
        appendLine("- 비교용 무료 결과는 영상에 넣지 않는다.")
        for (script in LISTENING_SCRIPTS) {
            appendLine("\n## ${script.title}\n\n${script.text}\n")
            appendLine("| 파일 | 발음 | 자연스러움 | 끊김 | 메모 |\n| --- | --- | --- | --- | --- |")
            samples.filter { it.scriptId == script.id }.forEach { appendLine("| ${it.fileName} | | | | |") }
        }
    }

    val answerKey: String = buildString {
        appendLine("# 정답표\n\n청취표에 점수를 모두 적은 뒤에 읽는다.\n\n시드: $seed\n\n| 파일 | 후보 |\n| --- | --- |")
        samples.forEach { appendLine("| ${it.fileName} | ${it.candidate} |") }
    }

    init {
        // 파일 이름도 청취표에 모두 들어 있다
        candidates.firstOrNull { sheet.contains(it, ignoreCase = true) }?.let {
            throw ListeningTestException("후보 이름이 청취표의 문구와 겹쳐 가릴 수 없습니다. 이름을 바꾸세요: $it")
        }
    }

    private companion object {
        val NAME = Regex("[가-힣A-Za-z0-9][가-힣A-Za-z0-9 ._-]{0,63}")
    }
}

/** 만든 도구나 음색이 적힐 수 있는 부가 정보를 버리고 소리와 기본 형식만 새 WAV 에 담는다. */
fun blindWav(source: ByteArray): ByteArray {
    fun reject(reason: String): Nothing = throw ListeningTestException("WAV 를 읽을 수 없습니다. $reason")
    val input = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN)
    fun tag(at: Int) = String(source, at, 4, Charsets.ISO_8859_1)
    if (source.size < 12 || tag(0) != "RIFF" || tag(8) != "WAVE") reject("RIFF WAVE 형식이 아닙니다.")
    var fmt = -1
    var data = -1
    var at = 12
    while (at <= source.size - 8) {
        val size = input.getInt(at + 4)
        if (size < 0 || size > source.size - at - 8) reject("적힌 길이가 파일보다 깁니다.")
        when (tag(at)) {
            "fmt " -> if (fmt < 0 && size >= 16) fmt = at + 8 else reject("fmt 가 잘못됐습니다.")
            "data" -> if (data < 0 && size > 0) data = at + 8 else reject("소리가 비었거나 나뉘어 있습니다.")
        }
        // 길이가 홀수면 한 바이트를 채워 둔다
        at += 8 + size + size % 2
    }
    if (fmt < 0 || data < 0) reject("fmt 나 data 가 없습니다.")
    val channels = input.getShort(fmt + 2).toInt()
    val rate = input.getInt(fmt + 4)
    val bits = input.getShort(fmt + 14).toInt()
    if (input.getShort(fmt).toInt() != 1 || bits != 16 || channels !in 1..2 || rate !in 8_000..192_000) {
        reject("16비트 PCM, 모노나 스테레오만 받습니다.")
    }
    val frame = channels * 2
    val size = input.getInt(data - 4)
    if (input.getInt(fmt + 8) != rate * frame || input.getShort(fmt + 12).toInt() != frame || size % frame != 0) {
        reject("fmt 와 소리의 길이가 맞지 않습니다.")
    }
    return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
        .put(source, fmt, 16)
        .put("data".toByteArray()).putInt(size).put(source, data, size)
        .array()
}
