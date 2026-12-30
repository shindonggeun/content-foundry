package foundry.domainlayer.publishing.domain.model

import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import java.text.Normalizer
import kotlin.math.abs

private const val TITLE_LIMIT = 100
private const val DESCRIPTION_BYTES = 5000
private val line = ONE_LINE_TEXT.withoutHiddenText()
private val hashtag = Regex("""#[\p{L}\p{N}_]+""")
private val separators = Regex("""[\p{P}\p{Z}\p{Cf}\s]+""")

private fun fold(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase()
private fun titleKey(value: String) = fold(value).replace(separators, "")

internal fun PublicationMetadata.formatErrors(): Set<MetadataProblem> = buildSet {
    if (titles.size != 3) add(MetadataProblem("/titles", MetadataError.TITLE_COUNT))
    if (description.isEmpty()) add(MetadataProblem("/description", MetadataError.DESCRIPTION_REQUIRED))
    if (hashtags.size > 60) add(MetadataProblem("/hashtags", MetadataError.TOO_MANY_HASHTAGS))
    // claim-pack v1은 주장 200개, 주장 하나에 근거 50개까지다.
    if (sourceVersionIds.size > 200 * 50) add(MetadataProblem("/sourceVersionIds", MetadataError.SOURCE_MISMATCH))
    if (!descriptionFits(emptyList())) add(MetadataProblem("/description", MetadataError.DESCRIPTION_TOO_LONG))
    if (isNotEmpty()) return@buildSet

    val seen = mutableSetOf<String>()
    titles.forEachIndexed { index, title ->
        val path = "/titles/$index"
        val value = title.text
        if (value.length > 2 * TITLE_LIMIT || value.codePointCount(0, value.length) > TITLE_LIMIT) {
            add(MetadataProblem(path, MetadataError.TITLE_TOO_LONG))
        } else if (!validLine(value) || titleKey(value).isEmpty()) {
            add(MetadataProblem(path, MetadataError.INVALID_TEXT))
        } else if (!seen.add(titleKey(value))) {
            add(MetadataProblem(path, MetadataError.DUPLICATE))
        }
    }
    description.forEachIndexed { index, part ->
        if (!validLine(part.text)) add(MetadataProblem("/description/$index", MetadataError.INVALID_TEXT))
    }
    val tags = mutableSetOf<String>()
    hashtags.forEachIndexed { index, tag ->
        if (!hashtag.matches(tag)) add(MetadataProblem("/hashtags/$index", MetadataError.INVALID_HASHTAG))
        else if (!tags.add(fold(tag))) add(MetadataProblem("/hashtags/$index", MetadataError.DUPLICATE))
    }
    if (sourceVersionIds.isEmpty()) add(MetadataProblem("/sourceVersionIds", MetadataError.MISSING_EVIDENCE))
    if (sourceVersionIds.distinct().size != sourceVersionIds.size) {
        add(MetadataProblem("/sourceVersionIds", MetadataError.DUPLICATE))
    }
}

// 해시태그와 출처 주소는 별도 필드에서만 조립한다.
private fun validLine(value: String) = line.matches(value) && value.none { it in "<>#\u2028\u2029" } &&
    !value.contains("://")

internal fun PublicationMetadata.descriptionFits(urls: List<String>): Boolean {
    // 줄과 태그 사이는 LF 또는 공백 하나, 섹션 사이는 LF 두 개다.
    var remaining = DESCRIPTION_BYTES
    val sections = listOf(description.asSequence().map { it.text }, hashtags.asSequence(), urls.asSequence())
    var firstSection = true
    for (section in sections) {
        var firstLine = true
        for (text in section) {
            if (!firstLine) remaining-- else if (!firstSection) remaining -= 2
            if (text.length > remaining) return false
            remaining -= text.toByteArray(Charsets.UTF_8).size
            if (remaining < 0) return false
            firstLine = false
            firstSection = false
        }
    }
    return true
}

internal fun PublicationMetadata.similarTitles(recent: List<RecentTitle>): Set<String> = buildSet {
    val keys = recent.map { titleKey(it.title).codePoints().toArray() }
    titles.forEachIndexed { index, title ->
        val candidate = titleKey(title.text).codePoints().toArray()
        if (keys.any { similar(candidate, it) }) add("/titles/$index")
    }
}

/** 정규화한 코드 포인트 기준으로 6자 미만은 일치만, 그 외에는 긴 쪽의 25%까지 편집을 허용한다. */
private fun similar(a: IntArray, b: IntArray): Boolean {
    if (a.contentEquals(b)) return true
    val limit = maxOf(a.size, b.size) / 4
    if (minOf(a.size, b.size) < 6 || abs(a.size - b.size) > limit) return false

    // 레벤슈타인 거리의 직전 행만 유지한다. 한 행 전체가 한도를 넘으면 이후에도 일치할 수 없다.
    val distances = IntArray(a.size + 1) { it }
    for (i in b.indices) {
        var diagonal = distances[0]
        distances[0] = i + 1
        var minimum = distances[0]
        for (j in a.indices) {
            val above = distances[j + 1]
            val replace = if (a[j] == b[i]) diagonal else diagonal + 1
            distances[j + 1] = minOf(replace, above + 1, distances[j] + 1)
            minimum = minOf(minimum, distances[j + 1])
            diagonal = above
        }
        if (minimum > limit) return false
    }
    return distances.last() <= limit
}
