package foundry.domainlayer.job.application.service

import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.Revision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneTool
import foundry.domainlayer.content.domain.model.approvableWith
import foundry.domainlayer.content.domain.model.contentHash
import foundry.domainlayer.content.domain.model.problems
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.domainlayer.content.domain.model.videoTools
import foundry.global.hash.stableHash
import java.time.Instant
import java.util.Collections
import java.util.UUID

internal enum class FirstSubject { TOPIC, EVIDENCE, SCRIPT, PRODUCTION }

internal data class SubjectVersion(val id: UUID, val version: Int, val hash: String) {
    init {
        require(version > 0 && hash.matches(Regex("[0-9a-f]{64}")))
    }
}

internal data class FirstApproval(
    val approvalId: UUID,
    val channelId: UUID,
    val contentId: UUID,
    val subject: FirstSubject,
    val target: SubjectVersion,
    val decision: ApprovalDecision,
)

internal enum class VisualRoute { IMAGE, VIDEO, IMAGE_TO_VIDEO, MANUAL_VIDEO }

internal data class SceneProduction(val sceneId: UUID, val route: VisualRoute, val manual: SceneTool? = null) {
    init {
        require((route == VisualRoute.MANUAL_VIDEO) == (manual != null))
        if (manual != null) {
            require(manual.sceneId == sceneId && manual.version >= 0 && manual.settingsVersion > 0)
            require(videoTools.getValue(manual.tool).manual && manual.tool.enabled)
        }
    }
}

/** 줄 계획의 한 줄. lineKey가 같으면 같은 음성을 쓴다. */
internal data class SpokenLine(val sceneId: UUID, val lineKey: String) {
    init {
        require(lineKey.matches(Regex("[0-9a-f]{64}")))
    }
}

/** 저장된 줄 계획(트랙). lines는 트랙의 줄 순서다. */
internal data class NarrationLines(val trackId: UUID, val lines: List<SpokenLine>)

/**
 * 현재 채널에서 다시 읽은 대상들. generation은 #46에서 다시 확인한 계획의 버전과 해시다.
 * evidenceApprovalId는 대본의 연결이 고정한 조사 회차의 지금 유효한 근거 승인이고, 연결 묶음이 없는 대본이면 null이다.
 * 연결 묶음이 있으면 근거 대상의 버전이 그 회차이고, 근거 결정이 그 승인이어야 한다.
 */
internal class ProductionReview(
    val channelId: UUID,
    revision: Revision,
    topic: SubjectVersion,
    evidence: SubjectVersion,
    evidenceApprovalId: UUID?,
    generation: SubjectVersion,
    val expiresAt: Instant,
    choices: List<SceneProduction>,
    narration: NarrationLines,
) {
    val contentId = revision.contentId
    val scenes: List<SceneProduction>
    val lineKeys: Map<UUID, List<String>>
    val targets: Map<FirstSubject, SubjectVersion>

    /** 대본의 해시에 들어간 근거 승인. 연결 묶음이 없으면 null이다. */
    val linkedEvidenceId = evidenceApprovalId.takeIf { revision.summary.claims != null }

    init {
        val summary = revision.summary
        val ordered = revision.scenes.sortedBy { it.seq }
        require(ordered.size == summary.sceneCount && ordered.indices.all { ordered[it].seq == it + 1 })
        require(ordered.map { it.id }.distinct().size == ordered.size)
        val draft = RevisionDraft(summary.title, ordered.map { it.content })
        require(draft.problems().isEmpty() && contentHash(draft) == summary.contentHash)
        require(summary.approvableWith(evidenceApprovalId)) { "대본에 연결한 근거의 유효한 승인이 필요합니다" }
        require(summary.claims == null || summary.claims.researchRevision == evidence.version) {
            "검토한 근거가 대본에 연결한 조사 회차가 아닙니다"
        }

        val byId = choices.associateBy { it.sceneId }
        require(byId.size == choices.size && choices.size == ordered.size)
        scenes = Collections.unmodifiableList(ordered.map { requireNotNull(byId[it.id]) })
        val lines = narration.lines.toList()
        lineKeys = Collections.unmodifiableMap(lines.groupBy({ it.sceneId }, { it.lineKey }))
        require(lineKeys.keys == byId.keys) { "모든 장면에 줄이 있고 줄의 장면이 이 대본에 있어야 합니다" }
        // 대본 해시에 들어가지 않는 장면 ID와 제작 선택, 줄 계획도 검토 시점에 고정한다.
        val productionHash = stableHash(
            "first-production-v2", summary.id.toString(), generation.hash, expiresAt.toString(),
            *scenes.flatMap {
                listOf(it.sceneId.toString(), it.route.name, it.manual?.tool?.name.orEmpty(), it.manual?.tag().orEmpty())
            }.toTypedArray(),
            narration.trackId.toString(),
            *lines.flatMap { listOf(it.sceneId.toString(), it.lineKey) }.toTypedArray(),
        )
        targets = Collections.unmodifiableMap(mapOf(
            FirstSubject.TOPIC to topic,
            FirstSubject.EVIDENCE to evidence,
            FirstSubject.SCRIPT to SubjectVersion(summary.id, summary.revisionNo, scriptSubjectHash(summary, evidenceApprovalId)),
            FirstSubject.PRODUCTION to generation.copy(hash = productionHash),
        ))
    }
}

internal enum class ProductionStepKind { IMAGE, VIDEO, MANUAL_VIDEO, SPEECH, CAPTIONS, RENDER, QC }

/** SPEECH는 여러 장면이 함께 쓸 수 있어 sceneId 대신 lineKey를 가진다. RENDER와 QC는 둘 다 없다. */
internal data class ProductionTask(
    val key: String,
    val kind: ProductionStepKind,
    val sceneId: UUID?,
    val lineKey: String?,
    val dependencies: Set<String>,
)

/** 실행하거나 저장하지 않는다. 같은 승인 기록의 재요청은 같은 작업 키를 제안한다. */
internal class ApprovedProductionPlan private constructor(val key: String, val tasks: List<ProductionTask>) {
    fun waitingForVideo(completed: Set<String>) = tasks.filter {
        it.kind == ProductionStepKind.MANUAL_VIDEO && it.key !in completed
    }

    /** 완료는 검증된 성공 결과만, requested는 이미 접수한 미완료 키만 담는다. */
    fun ready(completed: Set<String>, requested: Set<String> = emptySet()): List<ProductionTask> {
        val satisfied = mutableSetOf<String>()
        // 생성 순서가 위상 순서다. 선행 작업이 빠진 완료 표시는 후속 작업을 열지 않는다.
        return buildList {
            for (task in tasks) {
                if (!satisfied.containsAll(task.dependencies)) continue
                if (task.key in completed) satisfied.add(task.key)
                else if (task.kind != ProductionStepKind.MANUAL_VIDEO && task.key !in requested) add(task)
            }
        }
    }

    companion object {
        fun build(current: ProductionReview, approvals: List<FirstApproval>, at: Instant): ApprovedProductionPlan {
            require(at < current.expiresAt) { "제작 계획이 만료되었습니다" }
            val decisions = approvals.associateBy { it.subject }
            require(approvals.size == FirstSubject.entries.size && decisions.size == approvals.size)
            require(decisions.values.map { it.approvalId }.distinct().size == decisions.size)
            require(decisions.values.all {
                it.decision == ApprovalDecision.APPROVE && it.channelId == current.channelId &&
                    it.contentId == current.contentId && it.target == current.targets.getValue(it.subject)
            }) { "현재 대상과 일치하는 네 가지 승인이 필요합니다" }
            // 다시 승인한 근거의 앞 승인도 대상은 같다. 받으면 같은 제작의 작업 키가 둘이 된다.
            val evidenceId = decisions.getValue(FirstSubject.EVIDENCE).approvalId
            require(current.linkedEvidenceId == null || current.linkedEvidenceId == evidenceId) {
                "대본을 승인할 때의 근거 승인이 아닙니다"
            }

            val key = stableHash(
                "first-production-batch-v1", current.channelId.toString(), current.contentId.toString(),
                *FirstSubject.entries.flatMap { subject ->
                    val target = current.targets.getValue(subject)
                    // 내용이 같아도 반려 후 새로 승인했다면 이전 완료 결과를 쓰지 않는다.
                    listOf(
                        subject.name, decisions.getValue(subject).approvalId.toString(), target.id.toString(),
                        target.version.toString(), target.hash,
                    )
                }.toTypedArray(),
            )
            val tasks = buildList {
                fun addTask(
                    kind: ProductionStepKind,
                    sceneId: UUID?,
                    dependencies: Set<String> = emptySet(),
                    lineKey: String? = null,
                ): String {
                    val taskKey = stableHash(
                        "production-step-v2", key, kind.name, sceneId?.toString().orEmpty(), lineKey.orEmpty(),
                    )
                    add(ProductionTask(taskKey, kind, sceneId, lineKey, dependencies))
                    return taskKey
                }

                val inputs = mutableSetOf<String>()
                val speeches = mutableMapOf<String, String>()
                for ((id, route) in current.scenes) {
                    inputs += when (route) {
                        VisualRoute.IMAGE -> addTask(ProductionStepKind.IMAGE, id)
                        VisualRoute.VIDEO -> addTask(ProductionStepKind.VIDEO, id)
                        VisualRoute.IMAGE_TO_VIDEO -> {
                            val image = addTask(ProductionStepKind.IMAGE, id)
                            addTask(ProductionStepKind.VIDEO, id, setOf(image))
                        }
                        VisualRoute.MANUAL_VIDEO -> addTask(ProductionStepKind.MANUAL_VIDEO, id)
                    }
                    val spoken = current.lineKeys.getValue(id).map { lineKey ->
                        speeches.getOrPut(lineKey) { addTask(ProductionStepKind.SPEECH, null, lineKey = lineKey) }
                    }
                    inputs += addTask(ProductionStepKind.CAPTIONS, id, Collections.unmodifiableSet(spoken.toSet()))
                }
                val render = addTask(ProductionStepKind.RENDER, null, Collections.unmodifiableSet(inputs))
                addTask(ProductionStepKind.QC, null, setOf(render))
            }
            return ApprovedProductionPlan(key, tasks)
        }
    }
}
