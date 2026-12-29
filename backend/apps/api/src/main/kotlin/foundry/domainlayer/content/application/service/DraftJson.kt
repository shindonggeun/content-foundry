package foundry.domainlayer.content.application.service

import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.problems
import foundry.domainlayer.content.domain.model.sceneCountProblem
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import tools.jackson.core.JsonPointer
import tools.jackson.databind.JsonNode

/** 초안 전체에서 모르는 필드를 이만큼만 알려 준다. 응답이 읽은 글만큼 커지지 않는다. */
private const val MAX_UNKNOWN_FIELDS = 10

/** 응답에 옮기는 이름의 한도. 답변에서 찾은 JSON 은 키의 길이와 글자에 한도가 거의 없다. */
private const val MAX_FIELD_NAME = 100
private val FIELD_NAME = ONE_LINE_TEXT.withoutHiddenText()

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

/** [value] 는 [problems] 가 비었을 때만 있다. 이름은 읽은 객체 안의 JSON Pointer 이고, 객체 자체면 빈 문자열이다. */
class DraftReading<T>(val value: T?, val problems: Map<String, String>)

/**
 * `contracts/script-draft.schema.json` 의 객체를 읽는다. 콘텐츠 편집의 본문과 답변 속의 초안이 함께 쓴다.
 * [json] 은 중복 키를 거절하며 읽은 객체여야 한다. 모양이 맞아야 글자와 길이를 보므로, 두 종류의 이유를 함께 답하지 않는다.
 */
fun readRevisionDraft(json: JsonNode): DraftReading<RevisionDraft> {
    val shape = ShapeProblems().apply {
        check(json, DRAFT_FIELDS, at = "")
        // 장면 수가 틀리면 그 이유 하나만 답한다
        if (scenesProblem(json["scenes"]) == null) json["scenes"].values().forEachIndexed { index, scene ->
            val at = "/scenes/$index"
            if (scene.isObject) check(scene, SCENE_FIELDS, at) else found[at] = "객체여야 합니다"
        }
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

private fun <T> T.readingWith(problems: Map<String, String>): DraftReading<T> =
    DraftReading(takeIf { problems.isEmpty() }, problems.mapKeys { (name, _) -> "/$name" })

private class ShapeProblems {
    val found = linkedMapOf<String, String>()
    private var unknown = 0

    /** [at] 은 [json] 의 JSON Pointer 다. */
    fun check(json: JsonNode, fields: Map<String, (JsonNode?) -> String?>, at: String) {
        (json.propertyNames() - fields.keys).forEach { name ->
            if (unknown == MAX_UNKNOWN_FIELDS) return@forEach
            val readable = canRepeat(name)
            val path = if (readable) at + JsonPointer.empty().appendProperty(name) else at
            val reason = if (readable) "모르는 필드입니다" else "이름이 길거나 쓸 수 없는 문자가 든 모르는 필드가 있습니다"
            if (found.put(path, reason) == null) unknown++
        }
        fields.forEach { (name, problem) -> problem(json[name])?.let { found["$at/$name"] = it } }
    }
}

private fun canRepeat(name: String): Boolean =
    name.isEmpty() || (name.codePointCount(0, name.length) <= MAX_FIELD_NAME && FIELD_NAME.matches(name))

private fun requiredTextProblem(value: JsonNode?): String? =
    if (value == null || value.isNull) "필수입니다" else optionalTextProblem(value)

/** null 은 적지 않은 것과 같다. */
private fun optionalTextProblem(value: JsonNode?): String? =
    if (value == null || value.isNull || value.isString) null else "문자열이어야 합니다"

private fun scenesProblem(scenes: JsonNode?): String? = when {
    scenes == null || scenes.isNull -> "필수입니다"
    !scenes.isArray -> "배열이어야 합니다"
    else -> sceneCountProblem(scenes.size())
}

/** 길이가 int 를 넘으면 0 으로 읽는다. 0 도 범위 밖이라 초안의 규칙이 같은 이유로 거절한다. */
private fun JsonNode.toScene() = SceneDraft(
    durationMs = this["durationMs"].intValue(0),
    narration = this["narration"].stringValue(),
    caption = this["caption"].stringValue(),
    imagePrompt = this["imagePrompt"]?.stringValue(null),
    videoPrompt = this["videoPrompt"]?.stringValue(null),
)
