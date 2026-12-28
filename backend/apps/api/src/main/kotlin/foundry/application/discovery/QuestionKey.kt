package foundry.application.discovery

import foundry.application.stableHash
import java.text.Normalizer
import java.util.Locale

private const val VERSION = "question-v1"

private val QUOTES_AND_BRACKETS = Regex("""["'`“”‘’«»「」『』《》〈〉【】()\[\]{}]""")
private val SPACES = Regex("""(?U)\s+""")

/** 어절 양끝에서만 뗀다. 안에 있거나 여기 없는 기호는 `C++`, `HTTP/2` 처럼 이름의 일부다. NFKC 가 `…` 를 점 세 개로 바꾼다. */
private val PUNCTUATION = "?!.,~:;".toCharArray()

private val EMPHASIS = setOf("정말", "과연", "도대체")
private val INTERROGATIVES = setOf("왜", "어떻게")

/**
 * 의문 어미를 자모로 푼 것. `사라질까` 의 `ㄹ까` 처럼 앞 음절의 받침부터인 것은 받침 자모(U+11xx)로 적는다.
 * 긴 것부터 본다. `먹는가` 에서 `ㄴ가` 만 떼면 `먹느` 가 남는다.
 */
private val QUESTION_ENDINGS = listOf(
    "나", "나요", "\u11AF까", "\u11AF까요", "을까", "을까요", "\u11AB가", "\u11AB가요", "은가", "은가요", "는가", "는가요",
    "\u11B8니까", "습니까",
).map { Normalizer.normalize(it, Normalizer.Form.NFD) }.sortedByDescending { it.length }

/** `도` 는 떼지 않는다. `속도`, `온도` 처럼 낱말의 끝인 일이 더 많다. */
private val PARTICLES = listOf("에서", "으로", "은", "는", "이", "가", "을", "를", "의", "에", "로", "와", "과")

/**
 * 같은 질문이면 같은 해시. 표현의 차이만 무시하고 낱말과 어순은 그대로 본다.
 *
 * 애매하면 다르게 답한다. 잘못 묶인 질문은 이미 제외한 후보에 들어가 보이지 않게 된다.
 * 규칙을 바꾸면 저장한 해시와 어긋나므로 버전을 올린다.
 */
internal fun questionHash(question: String): String {
    val text = Normalizer.normalize(question, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(QUOTES_AND_BRACKETS, "")
    val words = text.split(SPACES).map { it.trim(*PUNCTUATION) }.filter { it.isNotEmpty() && it !in EMPHASIS }
    val (interrogatives, rest) = words.partition { it in INTERROGATIVES }
    val stems = rest.mapIndexed { i, word ->
        // 어미를 뗀 자리에서 조사를 또 찾지 않는다. "하는가" 의 "하" 처럼 짧은 어간만 남는다
        (if (i == rest.lastIndex) withoutQuestionEnding(word) else null) ?: withoutParticles(word)
    }
    return stableHash(VERSION, (interrogatives + stems).joinToString("").ifEmpty { text.trim() })
}

/** 의문 어미가 없으면 null. */
private fun withoutQuestionEnding(word: String): String? {
    val jamo = Normalizer.normalize(word, Normalizer.Form.NFD)
    val ending = QUESTION_ENDINGS.find { jamo.length > it.length && jamo.endsWith(it) } ?: return null
    return Normalizer.normalize(jamo.dropLast(ending.length), Normalizer.Form.NFC)
}

/** `데이터센터에서는` 처럼 겹친 조사도 뗀다. 한 음절만 남으면 떼지 않는다. `나이`, `종이` 의 `이` 는 조사가 아니다. */
private tailrec fun withoutParticles(word: String): String {
    val stem = word.removeSuffix(PARTICLES.find(word::endsWith) ?: return word)
    if (stem.isEmpty() || isHangul(stem.last()) && stem.count(::isHangul) < 2) return word
    return withoutParticles(stem)
}

private fun isHangul(char: Char) = char in '가'..'힣'
