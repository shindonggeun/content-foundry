package foundry.domainlayer.content.adapter.`in`.web

import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.problems
import foundry.domainlayer.content.domain.model.sceneCountProblem
import foundry.global.web.ErrorDetail
import foundry.global.web.InvalidRequestException
import foundry.global.web.TextField
import foundry.global.web.parseJsonObject
import foundry.global.web.problems
import tools.jackson.databind.JsonNode

/** 길이는 초안의 규칙이 본다. 여기서는 필드가 있는지와 값의 종류만 본다. */
private val ANY_LENGTH = 0..Int.MAX_VALUE
private val SCENE_CHECKS: Map<String, (JsonNode?) -> String?> = mapOf(
    "durationMs" to { if (it?.isIntegralNumber == true) null else "정수여야 합니다" },
    "narration" to TextField("narration", ANY_LENGTH)::problem,
    "caption" to TextField("caption", ANY_LENGTH)::problem,
    "imagePrompt" to TextField("imagePrompt", ANY_LENGTH, required = false)::problem,
    "videoPrompt" to TextField("videoPrompt", ANY_LENGTH, required = false)::problem,
)
private val CHECKS: Map<String, (JsonNode?) -> String?> = mapOf(
    "title" to TextField("title", ANY_LENGTH)::problem,
    "scenes" to ::scenesProblem,
)

/** 제목과 장면 전체를 읽는다. 모양이 맞아야 글자와 길이를 보므로, 두 종류의 이유를 함께 답하지 않는다. */
internal fun parseRevisionDraft(body: ByteArray): RevisionDraft {
    val root = parseJsonObject(body) { it.problems(CHECKS) + sceneProblems(it["scenes"]) }
    val draft = RevisionDraft(root["title"].stringValue(), root["scenes"].values().map { it.toScene() })
    val problems = draft.problems().map { (name, reason) -> ErrorDetail("/$name", reason) }
    if (problems.isNotEmpty()) throw InvalidRequestException(problems)
    return draft
}

private fun scenesProblem(scenes: JsonNode?): String? = when {
    scenes == null || scenes.isNull -> "필수입니다"
    !scenes.isArray -> "배열이어야 합니다"
    else -> sceneCountProblem(scenes.size())
}

/** 장면마다 틀린 곳. 장면 수가 틀리면 그 이유 하나만 답한다. */
private fun sceneProblems(scenes: JsonNode?): List<ErrorDetail> =
    if (scenesProblem(scenes) != null) emptyList() else scenes!!.values().flatMapIndexed { index, scene ->
        val at = "/scenes/$index"
        if (scene.isObject) scene.problems(SCENE_CHECKS, at) else listOf(ErrorDetail(at, "객체여야 합니다"))
    }

/** 길이가 int 를 넘으면 0 으로 읽는다. 0 도 범위 밖이라 초안의 규칙이 같은 이유로 거절한다. */
private fun JsonNode.toScene() = SceneDraft(
    durationMs = this["durationMs"].intValue(0),
    narration = this["narration"].stringValue(),
    caption = this["caption"].stringValue(),
    imagePrompt = this["imagePrompt"]?.stringValue(null),
    videoPrompt = this["videoPrompt"]?.stringValue(null),
)
