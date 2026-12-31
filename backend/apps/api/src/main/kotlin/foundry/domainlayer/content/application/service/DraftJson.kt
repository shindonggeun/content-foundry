package foundry.domainlayer.content.application.service

import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.problems
import foundry.domainlayer.content.domain.model.sceneCountProblem
import foundry.global.validation.DraftReading
import foundry.global.validation.ShapeProblems
import foundry.global.validation.optionalTextProblem
import foundry.global.validation.readingWith
import foundry.global.validation.requiredArrayProblem
import foundry.global.validation.requiredTextProblem
import tools.jackson.databind.JsonNode

private val SCENE_FIELDS: Map<String, (JsonNode?) -> String?> = mapOf(
    "durationMs" to { if (it?.isIntegralNumber == true) null else "정수여야 합니다" },
    "narration" to ::requiredTextProblem,
    "caption" to ::requiredTextProblem,
    "imagePrompt" to ::optionalTextProblem,
    "videoPrompt" to ::optionalTextProblem,
)
private val DRAFT_FIELDS: Map<String, (JsonNode?) -> String?> = mapOf(
    "title" to ::requiredTextProblem,
    "scenes" to ::scenesProblem,
)

/**
 * `contracts/script-draft.schema.json` 의 객체를 읽는다. 콘텐츠 편집의 본문과 답변 속의 초안이 함께 쓴다.
 * [json] 은 중복 키를 거절하며 읽은 객체여야 한다. 모양이 맞아야 글자와 길이를 보므로, 두 종류의 이유를 함께 답하지 않는다.
 */
fun readRevisionDraft(json: JsonNode): DraftReading<RevisionDraft> {
    val shape = ShapeProblems().apply {
        check(json, DRAFT_FIELDS, at = "")
        // 장면 수가 틀리면 그 이유 하나만 답한다
        if (scenesProblem(json["scenes"]) == null) checkEach(json["scenes"], SCENE_FIELDS, at = "/scenes")
    }
    if (shape.found.isNotEmpty()) return DraftReading(null, shape.found)
    val draft = RevisionDraft(json["title"].stringValue(), json["scenes"].values().map { it.toScene() })
    return draft.readingWith(draft.problems())
}

/** 스키마의 `$defs/scene` 객체 하나를 읽는다. 나머지는 [readRevisionDraft] 와 같다. */
fun readSceneDraft(json: JsonNode): DraftReading<SceneDraft> {
    val shape = ShapeProblems().apply { check(json, SCENE_FIELDS, at = "") }
    if (shape.found.isNotEmpty()) return DraftReading(null, shape.found)
    val scene = json.toScene()
    return scene.readingWith(scene.problems())
}

private fun scenesProblem(scenes: JsonNode?): String? = requiredArrayProblem(scenes, ::sceneCountProblem)

/** 길이가 int 를 넘으면 0 으로 읽는다. 0 도 범위 밖이라 초안의 규칙이 같은 이유로 거절한다. */
private fun JsonNode.toScene() = SceneDraft(
    durationMs = this["durationMs"].intValue(0),
    narration = this["narration"].stringValue(),
    caption = this["caption"].stringValue(),
    imagePrompt = this["imagePrompt"]?.stringValue(null),
    videoPrompt = this["videoPrompt"]?.stringValue(null),
)
