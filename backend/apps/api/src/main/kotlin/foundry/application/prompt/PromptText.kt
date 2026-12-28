package foundry.application.prompt

/** 이 이름으로 시작하는 변수는 보내는 사람이 아니라 채널이 채운다. */
const val CHANNEL_VARIABLE_PREFIX = "채널_"

private const val MAX_VARIABLES = 20

enum class ChannelVariable(val key: String) {
    TONE("채널_말투"),
    AUDIENCE("채널_시청자"),
    AVOID("채널_피할표현"),
    DURATION("채널_목표길이"),
    SCENE_COUNT("채널_장면수"),
}

/** `{{` 마다 한 번 맞는다. 그 자리가 변수가 아니면 이름이 빈 문자열이다. */
private val PLACEHOLDER = Regex("""\{\{(?:[ \t]*([가-힣A-Za-z0-9_]{1,30})[ \t]*\}\})?""")

/** 템플릿 본문. `{{이름}}` 만 변수이고 조건이나 반복은 없다. */
class PromptText(private val body: String) {
    private val names = PLACEHOLDER.findAll(body).map { it.groupValues[1] }.distinct().toList()

    /** 채널이 채울 변수의 이름. 본문에 나온 순서다. */
    val channelVariables: List<String> = names.filter { it.startsWith(CHANNEL_VARIABLE_PREFIX) }

    /** 보내는 사람이 채울 변수의 이름. 본문에 나온 순서다. */
    val variables: List<String> = names - channelVariables.toSet() - ""

    /** 저장할 수 없는 이유. */
    fun problems(): List<String> = buildList {
        if ("" in names) add("{{이름}} 으로 읽히지 않는 {{ 가 있습니다")
        if ((channelVariables - CHANNEL_KEYS).isNotEmpty()) {
            add("$CHANNEL_VARIABLE_PREFIX 로 시작하는 변수는 ${CHANNEL_KEYS.joinToString()} 만 쓸 수 있습니다")
        }
        if (names.size > MAX_VARIABLES) add("서로 다른 변수는 ${MAX_VARIABLES}개까지입니다")
    }

    /** 한 번만 채운다. 값 안의 `{{` 는 글자 그대로 남는다. [values] 에는 모든 변수의 값이 있어야 한다. */
    fun fill(values: Map<String, String>): String = PLACEHOLDER.replace(body) { values.getValue(it.groupValues[1]) }

    private companion object {
        val CHANNEL_KEYS = ChannelVariable.entries.map { it.key }.toSet()
    }
}
