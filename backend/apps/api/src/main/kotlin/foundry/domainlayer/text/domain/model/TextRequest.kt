package foundry.domainlayer.text.domain.model

import foundry.domainlayer.connection.domain.model.UsePurpose
import java.util.UUID

enum class TextProvider { FAKE, CHATGPT }

enum class TextRole { USER, ASSISTANT }

class TextMessage(val role: TextRole, val text: String)

/** 모델이 부를 수 있는 함수. [parameters] 는 이름과 설명이고 모두 필수인 문자열이다. */
class ToolSpec(val name: String, val description: String, val parameters: Map<String, String>)

/** 모델이 만든 값이라 [name] 과 [arguments] 는 선언과 다를 수 있다. */
class ToolCall(val id: String, val name: String, val arguments: Map<String, String>)

/** [output] 은 JSON 으로 쓸 수 있는 값만 담는다. */
class ToolResult(val callId: String, val output: Map<String, Any?>)

/** 다음 요청에 그대로 돌려줄 공급사 전용 값. 만든 어댑터만 안을 본다. */
interface TextCarry

/** 도구를 부른 응답 하나와 그 결과. */
class ToolTurn(val carry: TextCarry?, val results: List<ToolResult>)

/**
 * [requestedBy] 와 [purpose] 는 구독을 써도 되는 요청인지 정한다. 어댑터가 추측하지 않게 기본값을 두지 않는다.
 * [turns] 는 이 답변에서 이미 끝난 도구 왕복이다.
 */
class TextRequest(
    val requestedBy: UUID,
    val purpose: UsePurpose,
    val instructions: String,
    val messages: List<TextMessage>,
    val tools: List<ToolSpec> = emptyList(),
    val turns: List<ToolTurn> = emptyList(),
    /** 이 왕복에서 공급사에 허용한 내장 검색 횟수. 0 이면 도구를 보내지 않는다. */
    val webSearchLimit: Int = 0,
)
