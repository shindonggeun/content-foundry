package foundry.domainlayer.production.domain.model

import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.FirstReviewDecision
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.hash.stableHash
import java.util.UUID

/** 주제에는 버전이 없다. 바뀐 주제는 해시로 구별한다. */
private const val TOPIC_VERSION = 1

/** 승인이 가리키는 대상. 셋이 모두 같아야 같은 내용을 확인한 것이다. */
data class ApprovalTarget(val id: UUID, val version: Int, val hash: String)

/** 1차 확인이 함께 승인하는 대상 넷. */
data class ProductionTargets(
    val topic: ApprovalTarget,
    val evidence: ApprovalTarget,
    val script: ApprovalTarget,
    val production: ApprovalTarget,
)

/** [sceneNo] 는 1부터 센 장면 번호다. null 이면 제작 전체의 문제다. */
data class ProductionProblem(val sceneNo: Int?, val reason: String)

/** 지금 1차 확인을 하면 승인할 것. [problems] 가 있으면 승인해도 완성본을 만들 수 없어 접수하지 않는다. */
data class ProductionReview(
    /** 주제의 해시가 묶은 제목과 설명. */
    val topic: ReviewedTopic,
    val targets: ProductionTargets,
    /** 지금 유효한 근거 승인. 제작에 그대로 묶는다. */
    val evidenceApprovalId: UUID,
    /** 지금 유효한 대본 승인. 제작에 그대로 묶는다. 없으면 null 이고 접수할 때 대본도 함께 승인한다. */
    val scriptApprovalId: UUID?,
    /**
     * 마지막 결정이 이 주제를 지금 내용대로 승인했으면 그 ID. 있으면 새로 적지 않고 제작에 묶는다. 주제는 여러 콘텐츠가 함께 쓰므로
     * 새로 적으면 같은 주제의 다른 제작이 멈춘다.
     */
    val topicApprovalId: UUID?,
    /** 마지막 결정이 지금 연결한 영상과 줄 계획을 승인했으면 그 ID. */
    val productionApprovalId: UUID?,
    /** 대본 승인에 고정한 제작 설정. 대본도 함께 승인할 것이면 그때 고정할 지금 설정이다. */
    val settingsVersion: Int,
    val voiceSource: VoiceSource,
    val captionPresetId: String,
    /** 지금 확인할 줄 계획. 모든 줄에 음성이 있을 때만 해시에 든다. 장면 영상의 목소리를 쓰거나, 지금 승인과 발음 사전으로 저장한 계획이 없으면 null. */
    val narrationTrackId: UUID?,
    /** 해시를 계산한 장면. 장면 순서다. */
    val scenes: List<ProductionScene>,
    /** 영상을 연결하지 않은 장면을 접수한 뒤에 만든다. 해시에는 넣지 않는다. */
    val generates: Boolean,
    val problems: List<ProductionProblem>,
) {
    /** 접수하면 앱이 영상을 만들 장면. */
    val generatedScenes: List<ProductionScene> get() = if (generates) scenes.filter { it.clip == null } else emptyList()
}

/** 주제에서 1차 확인이 보는 것. */
class ReviewedTopic(val id: UUID, val title: String, val brief: String?, val status: TopicStatus) {
    /** 승인이 묶이는 해시 `approval-topic-v1`. 규칙을 바꾸면 접두어를 올린다. 없는 [brief] 는 이름째 빼서 빈 글과 구별한다. */
    fun target(): ApprovalTarget {
        val brief = brief?.let { arrayOf("brief", it) }.orEmpty()
        return ApprovalTarget(id, TOPIC_VERSION, stableHash("approval-topic-v1", "topicId", "$id", "title", title, *brief))
    }
}

/**
 * 제작 승인이 묶이는 해시 `first-production-v3`. 규칙을 바꾸면 접두어를 올린다. 그러면 저장된 제작은 모두 유효하지 않게 된다.
 *
 * revision 은 바뀌지 않으므로 장면의 글자와 길이는 넣지 않는다. 연결한 영상은 대본을 그대로 두고 바꿀 수 있어 모두 넣는다.
 * 음성 방식과 자막 모양은 같은 대본을 다시 승인하면 바뀔 수 있고 대본 승인의 해시에 없어 넣는다.
 * 연결이 없는 장면은 영상의 값을 이름째 뺀다. [scenes] 는 장면 순서다.
 * [narrationTrackId] 는 앱이 만든 음성을 쓸 때만 있다. 없으면 이름째 빼서 장면 영상의 목소리를 쓰는 앞의 승인을 그대로 둔다.
 */
fun productionSubjectHash(
    revisionId: UUID, voiceSource: VoiceSource, captionPresetId: String, scenes: List<ProductionScene>, narrationTrackId: UUID?,
): String {
    val parts = buildList {
        addAll(listOf("first-production-v3", "revisionId", "$revisionId"))
        addAll(listOf("voiceSource", voiceSource.name, "captionPresetId", captionPresetId))
        if (narrationTrackId != null) addAll(listOf("narrationTrackId", "$narrationTrackId"))
        for (scene in scenes) {
            addAll(listOf("sceneId", "${scene.id}"))
            val clip = scene.clip ?: continue
            addAll(listOf("assetId", "${clip.assetId}", "voiceChecked", "${clip.voiceChecked}", "tool", clip.tool.name))
            addAll(listOf("visibleWatermark", "${clip.visibleWatermark}", "width", "${clip.width}", "height", "${clip.height}"))
            addAll(listOf("durationMs", "${clip.durationMs}"))
        }
    }
    return stableHash(*parts.toTypedArray())
}

/**
 * 이 대상으로는 제작을 접수하지 않는 이유. 음성의 계획은 부르는 쪽이, 파일을 재거나 배치를 계산해야 아는 것은 render 가 본다.
 * @param generates 영상을 연결하지 않은 장면을 접수한 뒤에 만든다. 소리 없는 영상이라 앱이 만든 음성을 쓸 때만 true 다
 */
fun productionProblems(
    topic: ReviewedTopic, voiceSource: VoiceSource, scenes: List<ProductionScene>, generates: Boolean = false,
): List<ProductionProblem> =
    buildList {
        if (!topic.status.allowsContent) add(ProductionProblem(null, "보류하거나 반려한 주제입니다"))
        val clipVoice = voiceSource == VoiceSource.SCENE_VIDEO
        for (scene in scenes) {
            when {
                scene.clip == null && generates -> scene.missingPrompts()?.let { add(ProductionProblem(scene.seq, it)) }
                scene.clip == null -> add(ProductionProblem(scene.seq, "장면에 연결한 영상이 없습니다"))
                clipVoice && !scene.clip.voiceChecked ->
                    add(ProductionProblem(scene.seq, "연결한 영상의 목소리를 확인하지 않았습니다"))
            }
        }
    }

/** 그림과 영상을 만들 문구가 모두 있으면 null. */
private fun ProductionScene.missingPrompts(): String? = listOf("그림" to imagePrompt, "영상" to videoPrompt)
    .filter { (_, prompt) -> prompt.isNullOrBlank() }.map { (name, _) -> name }
    .ifEmpty { return null }
    .let { "장면에 연결한 영상이 없고, 만들 ${it.joinToString("과 ")} 문구도 없습니다" }

/** 이 결정이 [target] 을 본 대로 승인한 것인지. 대상의 마지막 결정에만 묻는다. 앞의 결정은 같은 내용이어도 쓰지 않는다. */
fun FirstReviewDecision.approves(target: ApprovalTarget): Boolean =
    decision == ApprovalDecision.APPROVE && ApprovalTarget(subjectId, subjectVersion, subjectHash) == target
