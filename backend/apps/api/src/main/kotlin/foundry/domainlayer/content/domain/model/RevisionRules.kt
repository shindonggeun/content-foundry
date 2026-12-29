package foundry.domainlayer.content.domain.model

import foundry.global.hash.stableHash
import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import java.text.Normalizer

private val SCENES = 1..60
private val DURATION_MS = 1..60_000

/**
 * 내용 해시 `content-v1`. 규칙을 바꾸면 저장된 해시와 어긋나므로 접두어를 올린다.
 *
 * ID, 순번, 시각은 넣지 않아 같은 내용이면 어느 콘텐츠에서도 같다. 값이 없는 선택 필드는 이름째 빼므로,
 * 선택 필드를 더해도 이미 저장한 해시는 그대로다.
 */
fun contentHash(draft: RevisionDraft): String {
    val parts = buildList {
        add("content-v1")
        addAll(listOf("title", draft.title, "scenes", draft.scenes.size.toString()))
        draft.scenes.forEach { scene ->
            addAll(listOf("durationMs", scene.durationMs.toString(), "narration", scene.narration, "caption", scene.caption))
            scene.imagePrompt?.let { addAll(listOf("imagePrompt", it)) }
            scene.videoPrompt?.let { addAll(listOf("videoPrompt", it)) }
        }
    }
    return stableHash(*parts.toTypedArray())
}

/** 검수하는 사람이 보지 못한 글자가 승인되어 공급사와 자막으로 나가지 않게 한다. */
private val TITLE_TEXT = ONE_LINE_TEXT.withoutHiddenText()
private val SCENE_TEXT = MULTI_LINE_TEXT.withoutHiddenText()

/**
 * 저장할 수 없는 이유. 이름은 `scenes/0/narration` 처럼 앞의 `/` 를 뺀 JSON Pointer 다. 문제가 없으면 비어 있다.
 *
 * 요청 본문으로 초안을 받는 컨트롤러는 한도를 다시 적지 않고 이 함수로 먼저 확인해 400 으로 답한다.
 */
fun RevisionDraft.problems(): Map<String, String> = buildMap {
    fun check(name: String, text: String?, maxLength: Int, allowed: Regex = SCENE_TEXT) {
        textProblem(text ?: return, maxLength, allowed)?.let { put(name, it) }
    }
    check("title", title, 100, TITLE_TEXT)
    sceneCountProblem(scenes.size)?.let { put("scenes", it) }
    scenes.forEachIndexed { index, scene ->
        if (scene.durationMs !in DURATION_MS) {
            put("scenes/$index/durationMs", "${DURATION_MS.first}~${DURATION_MS.last}ms 여야 합니다")
        }
        check("scenes/$index/narration", scene.narration, 1000)
        check("scenes/$index/caption", scene.caption, 500)
        check("scenes/$index/imagePrompt", scene.imagePrompt, 2000)
        check("scenes/$index/videoPrompt", scene.videoPrompt, 2000)
    }
}

/** 장면 수가 틀린 이유. 맞으면 null. 장면마다 이유를 적기 전에 먼저 보면 이유가 본문만큼 늘지 않는다. */
fun sceneCountProblem(count: Int): String? =
    if (count in SCENES) null else "장면은 ${SCENES.first}~${SCENES.last}개여야 합니다"

private fun textProblem(text: String, maxLength: Int, allowed: Regex): String? = when {
    text.codePointCount(0, text.length) !in 1..maxLength -> "1~${maxLength}자여야 합니다"
    !allowed.matches(text) -> "공백만 있거나 쓸 수 없는 문자가 있습니다"
    // 눈에 같은 글자가 다른 해시가 되지 않게 한다. 저장한 글자가 곧 해시한 글자라 조용히 고치지 않는다
    !Normalizer.isNormalized(text, Normalizer.Form.NFC) -> "NFC 로 정규화한 글자여야 합니다"
    else -> null
}
