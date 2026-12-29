package foundry.domainlayer.discovery.domain.model

import foundry.global.hash.stableHash
import java.text.Normalizer
import java.util.Locale

private const val VERSION = "question-v1"

private val QUOTES_AND_BRACKETS = Regex("""["'`“”‘’«»「」『』《》〈〉【】()\[\]{}]""")
private val SPACES = Regex("""(?U)\s+""")

/** 어절 양끝에서만 뗀다. 안에 있거나 여기 없는 기호는 `C++`, `HTTP/2` 처럼 이름의 일부다. NFKC 가 `…` 를 점 세 개로 바꾼다. */
private val PUNCTUATION = "?!.,~:;".toCharArray()

/** `.NET` 의 점은 이름이다. */
private val LEADING_PUNCTUATION = "?!,~:;".toCharArray()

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

/** 조사와, 앞 글자에 받침이 있어야 붙는지. 받침이 맞지 않으면 `소설가`, `번역가` 처럼 낱말의 끝이다. */
private val SUBJECT_PARTICLES = mapOf('은' to true, '는' to false, '이' to true, '가' to false)
private val OBJECT_PARTICLES = mapOf('을' to true, '를' to false)

/** `데이터센터에서는` 처럼 이 뒤에 붙은 `는` 은 주어를 나타내지 않는다. */
private val PLACE_PARTICLES = listOf("에", "에서", "로")

/**
 * 같은 질문이면 같은 해시. 표현의 차이만 무시하고 낱말과 어순은 그대로 본다.
 *
 * 애매하면 다르게 답한다. 잘못 묶인 질문은 이미 제외한 후보에 들어가 보이지 않게 된다.
 * 규칙을 바꾸면 저장한 해시와 어긋나므로 버전을 올린다.
 */
internal fun questionHash(question: String): String {
    val text = Normalizer.normalize(question, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(QUOTES_AND_BRACKETS, "")
    val words = text.split(SPACES)
        .map { it.trimStart(*LEADING_PUNCTUATION).trimEnd(*PUNCTUATION) }.filter { it.isNotEmpty() && it !in EMPHASIS }
    val (interrogatives, rest) = words.partition { it in INTERROGATIVES }
    // "케이블은 어떻게 고칠까" 와 "케이블을 어떻게 고칠까" 는 같다. 주어가 따로 있으면 목적어를 구별해야 한다.
    // 모두 떼면 "중국이 미국을" 과 "중국을 미국이" 가 같아진다
    val hasSubject = rest.dropLast(1).any { word ->
        val stem = withoutParticle(word, SUBJECT_PARTICLES)
        stem != word && PLACE_PARTICLES.none(stem::endsWith)
    }
    val particles = if (hasSubject) SUBJECT_PARTICLES else SUBJECT_PARTICLES + OBJECT_PARTICLES
    val stems = rest.mapIndexed { i, word ->
        // 어미를 뗀 자리에서 조사를 또 찾지 않는다. "하는가" 의 "하" 처럼 짧은 어간만 남는다
        (if (i == rest.lastIndex) withoutQuestionEnding(word) else null) ?: withoutParticle(word, particles)
    }
    return stableHash(VERSION, (interrogatives + stems).joinToString("").ifEmpty { text.trim() })
}

/** 의문 어미가 없으면 null. */
private fun withoutQuestionEnding(word: String): String? {
    val jamo = Normalizer.normalize(word, Normalizer.Form.NFD)
    val ending = QUESTION_ENDINGS.find { jamo.length > it.length && jamo.endsWith(it) } ?: return null
    return Normalizer.normalize(jamo.dropLast(ending.length), Normalizer.Form.NFC)
}

/** 하나만 뗀다. 한 음절만 남으면 떼지 않는다. `나이`, `종이` 의 `이` 는 조사가 아니다. */
private fun withoutParticle(word: String, particles: Map<Char, Boolean>): String {
    val afterFinal = particles[word.last()] ?: return word
    val stem = word.dropLast(1)
    val last = stem.lastOrNull() ?: return word
    // 로마자와 숫자는 읽는 소리를 몰라 받침을 따지지 않는다
    if (isHangul(last) && (stem.count(::isHangul) < 2 || hasFinal(last) != afterFinal)) return word
    return stem
}

private fun isHangul(char: Char) = char in '가'..'힣'

private fun hasFinal(syllable: Char) = (syllable - '가') % 28 != 0
