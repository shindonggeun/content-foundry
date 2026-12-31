package foundry.domainlayer.discovery.domain.model

/**
 * [part] 가 이 글에 그대로 있는지. 결과는 `String.contains` 와 같다(KMP).
 * 원문과 인용은 밖에서 온 글이라, 같은 글자가 반복되면 `contains` 는 두 길이의 곱만큼 걸린다.
 */
internal fun String.hasPart(part: String): Boolean {
    if (part.isEmpty()) return true
    // border[i] 는 part[0..i] 의 앞과 뒤가 겹치는 가장 긴 길이다
    val border = IntArray(part.length)
    var matched = 0
    for (index in 1..part.lastIndex) {
        while (matched > 0 && part[index] != part[matched]) matched = border[matched - 1]
        if (part[index] == part[matched]) matched++
        border[index] = matched
    }
    matched = 0
    for (char in this) {
        while (matched > 0 && char != part[matched]) matched = border[matched - 1]
        if (char == part[matched]) matched++
        if (matched == part.length) return true
    }
    return false
}
