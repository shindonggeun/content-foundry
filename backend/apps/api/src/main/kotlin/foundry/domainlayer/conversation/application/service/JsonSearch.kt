package foundry.domainlayer.conversation.application.service

import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** 답변에서 JSON 객체 하나를 찾은 결과. */
internal sealed interface JsonSearch {
    class Found(val json: JsonNode) : JsonSearch

    /** [reason] 에는 위치만 적고 글은 넣지 않는다. */
    class Missing(val reason: String) : JsonSearch
}

/** 객체 뒤에 설명이 이어질 수 있어 남은 글은 오류로 보지 않는다. Jackson 3 는 기본으로 거절한다. */
private val firstValue = JsonMapper.builder()
    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
    .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .build()

/**
 * `{` 로 시작하는 코드 블록이 하나면 그 안에서, 없으면 글의 첫 `{` 에서 객체 하나를 읽는다.
 * 배열이거나 객체가 이어져 어느 것인지 모르면 고르지 않는다. 읽기를 한 번만 해서, 여는 괄호만 많은 글도 길이에 비례한
 * 시간에 끝난다.
 */
internal fun findJsonObject(text: String): JsonSearch {
    val blocks = codeBlocks(text).mapNotNull { block ->
        block.firstOrNull { !text[it].isWhitespace() }?.let { it..block.last }
    }
    val objects = blocks.filter { text[it.first] == '{' }
    if (objects.size > 1) return JsonSearch.Missing("`{` 로 시작하는 코드 블록이 ${objects.size}개입니다. 하나만 남겨 주세요")
    val block = objects.singleOrNull()
    val start = block?.first ?: text.indexOf('{')
    val array = if (block == null) blocks.find { text[it.first] == '[' } else null
    // `[장면 1]` 로 시작하는 글은 배열이 아니다
    if (array != null && (start in array || isArray(text.substring(array)))) {
        return JsonSearch.Missing("${text.lineAt(array.first)}번째 줄의 코드 블록은 배열입니다. JSON 객체 하나가 필요합니다")
    }
    if (start < 0) return JsonSearch.Missing("JSON 객체를 찾지 못했습니다")
    val source = text.substring(start, block?.let { it.last + 1 } ?: text.length)
    val line = text.lineAt(start)
    val (json, rest) = try {
        firstValue.createParser(source).use { parser ->
            val json = firstValue.readTree(parser)
            json to source.substring(parser.currentLocation().charOffset.toInt())
        }
    } catch (e: JacksonException) {
        // Jackson 의 오류 문장에는 읽던 글이 섞인다
        val at = line + (e.location?.lineNr ?: 1).coerceAtLeast(1) - 1
        return JsonSearch.Missing("${at}번째 줄에서 JSON 을 읽지 못했습니다")
    }
    val next = rest.firstOrNull { !it.isWhitespace() }
    return when {
        block != null && next != null ->
            JsonSearch.Missing("${line}번째 줄에서 시작한 코드 블록에 JSON 객체 하나 말고 다른 것이 있습니다")
        next == ']' || text.substring(0, start).trimEnd().endsWith('[') ->
            JsonSearch.Missing("${line}번째 줄의 JSON 은 배열입니다. 객체 하나가 필요합니다")
        rest.firstOrNull { !it.isWhitespace() && it !in ",;" } == '{' ->
            JsonSearch.Missing("JSON 객체가 둘 이상 이어져 있습니다. 하나만 남겨 주세요")
        else -> JsonSearch.Found(json)
    }
}

private fun isArray(text: String): Boolean = try {
    firstValue.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text).isArray
} catch (_: JacksonException) {
    false
}

private fun String.lineAt(index: Int): Int = substring(0, index).count { it == '\n' } + 1

/** 백틱 세 개 이상으로 여닫는 코드 블록 안의 범위. 닫지 않은 블록은 글 끝까지다. */
private fun codeBlocks(text: String): List<IntRange> {
    val blocks = mutableListOf<IntRange>()
    var fence = 0
    var contentStart = 0
    var lineStart = 0
    for (line in text.splitToSequence('\n')) {
        val nextLine = lineStart + line.length + 1
        val trimmed = line.trim(' ', '\t', '\r')
        val ticks = trimmed.takeWhile { it == '`' }.length
        if (fence == 0) {
            // 뒤에 백틱이 또 있으면 한 줄 안에서 여닫은 코드다
            if (ticks >= 3 && trimmed.indexOf('`', ticks) < 0) {
                fence = ticks
                contentStart = nextLine
            }
        } else if (ticks >= fence && ticks == trimmed.length) {
            blocks += contentStart until lineStart
            fence = 0
        }
        lineStart = nextLine
    }
    if (fence > 0) blocks += contentStart until text.length
    return blocks
}
