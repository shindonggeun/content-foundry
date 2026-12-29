package foundry.domainlayer.discovery.domain.model

import foundry.global.error.UnprocessableRequestException
import java.util.UUID

private const val MAX_ROWS = 200
private val COLUMNS = listOf("question", "memo", "link")

/**
 * 첫 줄은 열 이름이다. 하나라도 틀리면 줄마다 이유를 담아 모두 거절한다.
 * 이유의 이름은 `csv/줄 번호` 이고, 여러 줄에 걸친 행은 시작한 줄로 적는다.
 * @throws UnprocessableRequestException 읽을 수 없는 CSV 거나 받을 수 없는 값이 있다
 */
internal fun parseCandidateCsv(text: String, createdBy: UUID): List<NewSignal> {
    // Excel 은 UTF-8 로 저장할 때 BOM 을 붙인다
    val records = csvRecords(text.removePrefix("\uFEFF"))
    val header = records.firstOrNull()
    if (header?.fields != COLUMNS) refuse("csv/${header?.line ?: 1}" to "첫 줄은 ${COLUMNS.joinToString(",")} 여야 합니다")
    val rows = records.drop(1)
    if (rows.size !in 1..MAX_ROWS) refuse("csv" to "1~${MAX_ROWS}행이어야 합니다")
    val problems = rows.mapNotNull { row -> row.problem()?.let { "csv/${row.line}" to it } }
    if (problems.isNotEmpty()) refuse(*problems.toTypedArray())
    return rows.map { (_, fields) ->
        val (question, memo, link) = fields
        NewSignal(SignalKind.CSV, question, memo.ifEmpty { null }, link.ifEmpty { null }, createdBy = createdBy)
    }
}

private fun refuse(vararg reasons: Pair<String, String>): Nothing = throw UnprocessableRequestException(mapOf(*reasons))

private data class Row(val line: Int, val fields: List<String>)

private fun Row.problem(): String? {
    if (fields.size != COLUMNS.size) return "열이 ${COLUMNS.size}개여야 합니다"
    val (question, memo, link) = fields
    return listOfNotNull(
        "question 은 1~${MAX_QUESTION_LENGTH}자의 한 줄이어야 합니다".takeUnless { question.fits(MAX_QUESTION_LENGTH, QUESTION_TEXT) },
        "memo 는 ${MAX_MEMO_LENGTH}자까지입니다".takeUnless { memo.isEmpty() || memo.fits(MAX_MEMO_LENGTH, MEMO_TEXT) },
        "link 는 http(s) 주소여야 합니다".takeUnless { link.isEmpty() || link.fits(MAX_URL_LENGTH, LINK_TEXT) },
    ).joinToString(". ").ifEmpty { null }
}

private fun String.fits(maximum: Int, pattern: Regex) = codePointCount(0, length) <= maximum && pattern.matches(this)

/** RFC 4180. 따옴표 안의 쉼표와 줄바꿈은 값이고, 빈 줄은 건너뛴다. */
private fun csvRecords(text: String): List<Row> {
    // 셀 안의 줄바꿈도 \n 하나로 맞춘다. 제어 문자인 \r 은 메모가 받지 않는다
    val input = text.replace("\r\n", "\n")
    val records = mutableListOf<Row>()
    var fields = mutableListOf<String>()
    val field = StringBuilder()
    var line = 1
    var start = 1
    var quotedAt: Int? = null

    fun endRecord() {
        fields += field.toString()
        field.clear()
        if (fields != listOf("")) records += Row(start, fields)
        fields = mutableListOf()
    }

    var i = 0
    while (i < input.length) {
        val char = input[i++]
        if (char == '\n') line++
        when {
            quotedAt != null && char != '"' -> field.append(char)
            quotedAt != null && input.getOrNull(i) == '"' -> field.append(input[i++])
            quotedAt != null -> quotedAt = null
            char == '"' && field.isEmpty() -> quotedAt = line
            char == ',' -> {
                fields += field.toString()
                field.clear()
            }
            char == '\n' -> {
                endRecord()
                start = line
            }
            else -> field.append(char)
        }
    }
    quotedAt?.let { refuse("csv/$it" to "따옴표를 닫지 않았습니다") }
    endRecord()
    return records
}
