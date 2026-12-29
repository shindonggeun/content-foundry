package foundry

import foundry.application.discovery.NewSignal
import foundry.application.discovery.SignalKind
import foundry.application.discovery.parseCandidateCsv
import foundry.global.error.UnprocessableRequestException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

private const val HEADER = "question,memo,link"

class CandidateCsvTest {
    private val user = UUID.randomUUID()

    @Test
    fun `quoted cells keep commas, quotes and line breaks`() {
        val rows = parse(
            "\uFEFF$HEADER\r\n" +
                "AI는 왜 틀릴까?,,\r\n" +
                "\"왜, \"\"환각\"\"일까\",\"첫 줄\r\n둘째 줄\",https://news.example/1\r\n" +
                "\r\n" +
                "마지막,메모,",
        )
        assertEquals(
            listOf(
                listOf("AI는 왜 틀릴까?", null, null),
                listOf("왜, \"환각\"일까", "첫 줄\n둘째 줄", "https://news.example/1"),
                listOf("마지막", "메모", null),
            ),
            rows.map { listOf(it.question, it.memo, it.link) },
        )
        assertEquals(setOf(SignalKind.CSV to user), rows.map { it.kind to it.createdBy }.toSet())
    }

    @Test
    fun `every wrong line is reported by the line it starts on`() {
        val long = "가".repeat(201)
        val csv = """
            $HEADER
            좋은 질문,"여러
            줄 메모",
            ,메모,
            $long,,
            열이 모자람,메모
            질문,메모,javascript:alert(1)
            질문,,ftp://news.example/1
        """.trimIndent()
        val reasons = refused(csv)
        assertEquals(setOf("csv/4", "csv/5", "csv/6", "csv/7", "csv/8"), reasons.keys)
        assertEquals("열이 3개여야 합니다", reasons["csv/6"])
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "question,memo\n질문,메모", "질문,메모,https://news.example/1", "memo,question,link\n,질문,"])
    fun `the header must name the three columns`(csv: String) = assertEquals(setOf("csv/1"), refused(csv).keys)

    @Test
    fun `an open quote is reported where it starts`() =
        assertEquals(setOf("csv/3"), refused("$HEADER\n질문,,\n둘째,\"메모,\n셋째,,").keys)

    @Test
    fun `one to two hundred rows`() {
        val rows = List(200) { "질문 $it,," }
        assertEquals(200, parse((listOf(HEADER) + rows).joinToString("\n")).size)
        assertEquals(setOf("csv"), refused((listOf(HEADER) + rows + "하나 더,,").joinToString("\n")).keys)
        assertEquals(setOf("csv"), refused("$HEADER\n").keys)
    }

    private fun parse(csv: String): List<NewSignal> = parseCandidateCsv(csv, user)

    private fun refused(csv: String): Map<String, String> =
        assertThrows(UnprocessableRequestException::class.java) { parse(csv) }.reasons
}
