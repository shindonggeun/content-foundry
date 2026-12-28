package foundry

import foundry.application.discovery.questionHash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** 묶는 규칙 question-v1. P2-21 */
class QuestionKeyTest {
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            // 대소문자, 전각
            "ai는 왜 물을 많이 쓸까|AI는 왜 물을 많이 쓸까",
            "ＡＩ는 왜 물을 많이 쓸까？|AI는 왜 물을 많이 쓸까?",
            // 문장부호, 따옴표
            "AI는 왜 물을 많이 쓸까?!|AI는 왜 물을 많이 쓸까",
            "\"AI\"는, 왜 물을 많이 쓸까…|AI는 왜 물을 많이 쓸까",
            "HTTP/2는 왜 빠를까|「HTTP/2」는 왜 빠를까?",
            // 띄어쓰기
            "데이터센터는 왜 물을 쓸까|데이터 센터는 왜 물을 쓸까",
            "  해저   케이블은 어떻게 고칠까|해저 케이블은 어떻게 고칠까",
            // 주제와 주어의 조사 교체, 생략
            "인공지능이 왜 거짓말을 할까|인공지능은 왜 거짓말을 할까",
            "데이터센터에서는 왜 바람을 쓸까|데이터센터에서 왜 바람을 쓸까",
            "해저 케이블 왜 끊어질까|해저 케이블이 왜 끊어질까",
            "AI 학습용 데이터는?|AI 학습용 데이터",
            "GPT-4가 왜 느려졌을까|GPT-4는 왜 느려졌을까",
            "우리나라의 인구가 왜 줄어들까|우리나라의 인구는 왜 줄어들까",
            "해저 케이블은 어떻게 고칠까|해저 케이블을 어떻게 고칠까",
            "해저 케이블 어떻게 고칠까|해저 케이블을 어떻게 고칠까",
            // 의문 어미
            "파란색 하늘은 왜 사라질까|파란색 하늘은 왜 사라지나요",
            "파란색 하늘은 왜 사라질까|파란색 하늘은 왜 사라지는가?",
            "파란색 하늘은 왜 사라질까요|파란색 하늘은 왜 사라집니까",
            "해저 케이블은 왜 끊어졌을까|해저 케이블은 왜 끊어졌나",
            "토큰이란 무엇일까|토큰이란 무엇인가요",
            "GPU는 왜 많을까|GPU는 왜 많은가",
            // 의문사 위치, 강조
            "왜 인공지능은 거짓말을 할까|인공지능은 왜 거짓말을 할까",
            "인터넷은 어떻게 바다를 건너갈까|어떻게 인터넷은 바다를 건너갈까",
            "인공지능은 정말 거짓말을 할까|인공지능은 거짓말을 할까",
            "도대체 인공지능은 왜 거짓말을 할까|인공지능은 왜 거짓말을 할까",
        ],
    )
    fun `the same question written differently has one key`(one: String, other: String) =
        assertEquals(questionHash(one), questionHash(other))

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "AI가 사람을 이길까|사람이 AI를 이길까",
            // 목적어와 주어
            "중국이 미국을 앞설까|중국을 미국이 앞설까",
            "AI를 만드는 사람은 누구일까|AI가 만드는 사람은 누구일까",
            "서울에서 부산으로 왜 옮길까|서울로 부산에서 왜 옮길까",
            "물이 사막을 없앨까|물을 사막이 없앨까",
            "번역가를 왜 뽑을까|번역을 왜 뽑을까",
            // 조사와 글자가 같은 낱말의 끝
            "AI가 번역가를 대체할까|AI가 번역을 대체할까",
            "소설가는 왜 사라질까|소설은 왜 사라질까",
            "소설가 왜 사라질까|소설 왜 사라질까",
            "소아과는 왜 줄어들까|소아는 왜 줄어들까",
            "전문의는 왜 부족할까|전문가는 왜 부족할까",
            "원자로는 어떻게 움직일까|원자는 어떻게 움직일까",
            ".NET은 왜 느릴까|NET은 왜 느릴까",
            "IPv4에서 IPv6로 왜 바꿀까|IPv6에서 IPv4로 왜 바꿀까",
            "C++는 왜 빠를까|C#은 왜 빠를까",
            "C++는 왜 빠를까|C는 왜 빠를까",
            "C#은 왜 빠를까|C는 왜 빠를까",
            "AI 학습은 왜 비쌀까|AI 추론은 왜 비쌀까",
            "인터넷 속도는 왜 느릴까|인터넷 속은 왜 느릴까",
            "해상도는 왜 중요할까|해상은 왜 중요할까",
            "하늘이 파란 이유|하늘은 왜 파랄까",
            "인공지능은 왜 거짓말을 할까|인공지능은 어떻게 거짓말을 할까",
            // 한 음절 명사의 끝 글자는 조사인지 알 수 없다
            "나이 왜 셀까|나 왜 셀까",
            "종이는 왜 접힐까|종은 왜 접힐까",
            "1 < 2 일까|1 > 2 일까",
            "?|!",
        ],
    )
    fun `different questions have different keys`(one: String, other: String) =
        assertNotEquals(questionHash(one), questionHash(other))
}
