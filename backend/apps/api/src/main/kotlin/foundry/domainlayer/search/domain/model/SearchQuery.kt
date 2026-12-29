package foundry.domainlayer.search.domain.model

/** `web_searches.query` 와 같다. */
private const val MAX_QUERY_CHARS = 200

/** 모델이 보낸 그대로의 길이. 합쳐질 공백과 자모로 풀어 쓴 한글을 넉넉히 받는다. */
private const val MAX_RAW_LENGTH = 2_000

/**
 * 검색 서버에 그대로 보내고 기록하는 검색어.
 *
 * SearXNG 는 `!` 로 시작하는 단어로 엔진을 바꾸거나 밖으로 이동시키고, `:` 로 언어를, `<` 로 제한 시간을 바꾼다.
 * 모델이 서버의 설정을 바꾸지 못하게 단어 앞의 이 글자들을 뗀다.
 */
class SearchQuery private constructor(val value: String) {
    companion object {
        /** 비었거나 너무 길면 null. */
        fun parse(raw: String): SearchQuery? {
            if (raw.length > MAX_RAW_LENGTH) return null
            val words = oneLine(raw).split(' ').map { it.trimStart('!', ':', '<') }.filter { it.isNotEmpty() }
            val value = words.joinToString(" ")
            return if (value.isEmpty() || value.codePointCount(0, value.length) > MAX_QUERY_CHARS) null else SearchQuery(value)
        }
    }
}
