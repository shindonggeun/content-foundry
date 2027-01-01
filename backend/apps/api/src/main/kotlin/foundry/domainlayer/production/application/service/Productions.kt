package foundry.domainlayer.production.application.service

import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.service.EvidenceDecisions
import foundry.domainlayer.content.application.service.FirstReviewDecisions
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ApprovedProductionSettings
import foundry.domainlayer.content.domain.model.EvidenceDecision
import foundry.domainlayer.content.domain.model.FirstReviewSubject
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.ScriptApproval
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.domainlayer.discovery.application.service.EvidenceApprovals
import foundry.domainlayer.production.application.port.out.ProductionSources
import foundry.domainlayer.production.application.port.out.ProductionStore
import foundry.domainlayer.production.application.port.out.ReviewedContent
import foundry.domainlayer.production.application.port.out.SceneAssetStore
import foundry.domainlayer.production.domain.model.ApprovalTarget
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionProblem
import foundry.domainlayer.production.domain.model.ProductionReview
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.production.domain.model.ProductionStop
import foundry.domainlayer.production.domain.model.ProductionTargets
import foundry.domainlayer.production.domain.model.approves
import foundry.domainlayer.production.domain.model.productionProblems
import foundry.domainlayer.production.domain.model.productionSubjectHash
import foundry.domainlayer.speech.application.service.NarrationPlanService
import foundry.domainlayer.speech.domain.model.NarrationPlanRejectedException
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * 1차 확인의 대상과, 접수한 제작이 지금도 유효한지의 판정(ADR-085). API 의 접수와 worker 의 합성이 같은 계산을 쓰므로 역할에
 * 묶지 않는다. 권한, 콘텐츠의 상태와 보관은 보지 않으므로 부르는 쪽이 확인한다.
 */
@Service
class Productions(
    private val productions: ProductionStore,
    private val sources: ProductionSources,
    private val sceneAssets: SceneAssetStore,
    private val topics: TopicReader,
    private val scripts: ScriptApprovals,
    private val evidence: EvidenceApprovals,
    private val evidenceDecisions: EvidenceDecisions,
    private val decisions: FirstReviewDecisions,
    private val narrations: NarrationPlanService,
) {
    /** 지금 확인할 줄 계획. 없으면 [problems] 가 그 이유다. [reviewedTrackId] 는 모든 줄을 들을 수 있을 때만 있다. */
    private class Narration(val trackId: UUID?, val reviewedTrackId: UUID?, val problems: List<ProductionProblem>)

    /** 승인과 그때 고정한 설정을 함께 다룬다. 실행 중에는 현재 채널 설정으로 보충하지 않는다. */
    private class ApprovedScript(val approval: ScriptApproval, val settings: ApprovedProductionSettings)

    /** 제작 승인이 확인한 줄 계획. 장면 영상의 목소리를 쓰면 null. */
    private class Confirmed(val narrationTrackId: UUID?)

    /** 콘텐츠의 지금 제작. 아직 없으면 null. 유효하다는 뜻은 아니다. */
    fun findCurrent(channelId: UUID, contentId: UUID): Production? = productions.findCurrent(channelId, contentId)

    /** 이 채널의 제작이 아니면 null. */
    fun find(channelId: UUID, productionId: UUID): Production? = productions.find(channelId, productionId)

    /**
     * 제작의 장면과 지금 연결한 영상을 장면 순서로 읽는다. 잠그지 않아 접수한 뒤에 바꾼 영상이 나올 수 있다. [findStop] 이 null 을
     * 준 트랜잭션에서 읽으면 확인한 그 영상이다.
     */
    fun findScenes(production: Production): List<ProductionScene> =
        sources.findScenes(production.channelId, production.revisionId)

    /** 이 제작에서 앱이 만든 장면 영상의 파일 ID 를 장면 ID 로 찾는다. 접수한 뒤에 생겨 승인의 해시와 [findStop] 은 보지 않는다. */
    fun findGeneratedVideos(production: Production): Map<UUID, UUID> = sceneAssets.findVideos(production)

    /**
     * 제작이 묶은 대본 승인에 고정한 실행 설정. 그 승인이 지금 유효하지 않으면 null 이다. 근거의 만료는 잠금이 막지 못해
     * [findStop] 이 null 을 준 트랜잭션에서도 그럴 수 있다.
     */
    internal fun findApprovedSettings(production: Production): ApprovedProductionSettings? = findScript(production)?.settings

    fun findCaptionPreset(production: Production): String? = findApprovedSettings(production)?.values?.captionPresetId

    /**
     * 앱이 만든 음성을 쓰는 제작이면 사람이 확인한 줄 계획. 그 뒤에 발음 사전이 바뀌어도 그대로다. 장면 영상의 목소리를 쓰면 null.
     * [findStop] 이 null 을 준 트랜잭션에서 읽는다.
     * @throws ApprovalStaleException 확인한 것과 지금이 다르다. 근거의 만료는 그 트랜잭션에서도 생긴다
     */
    fun findNarrationTrack(production: Production): UUID? =
        (findScript(production)?.let { findConfirmed(production, it) } ?: throw ApprovalStaleException()).narrationTrackId

    /**
     * 콘텐츠를 지금 1차 확인하면 승인할 대상 넷. 아무것도 잠그지 않아 읽은 뒤에 바뀔 수 있다. 보여 줄 때 쓴다.
     * 유효한 대본 승인이 없으면 [revision] 을 [current] 설정으로 승인할 때의 대상이다. 대본을 승인할 수 있는 상태인지는 보지 않는다.
     * @param canGenerate 이 환경이 영상을 연결하지 않은 장면을 만드는지. 앱이 만든 음성을 쓰는 제작의 [ProductionReview.problems] 만
     *   달라지고 대상과 해시는 같다
     * @throws ResourceNotFoundException 이 채널의 콘텐츠가 아니다
     * @throws ApprovalStaleException 유효한 근거 승인이 없다. 대본에 연결한 조사 회차를 승인하지 않은 것도 같다. [revision] 이 현재
     *   revision 이 아닌 것도 같다
     */
    fun review(
        channelId: UUID, contentId: UUID, revision: RevisionSummary, current: ProductionSettings, canGenerate: Boolean = false,
    ): ProductionReview {
        val content = sources.findContent(channelId, contentId) ?: throw ResourceNotFoundException()
        if (content.revisionId != revision.id) throw ApprovalStaleException()
        val approvedEvidence = findEvidence(channelId, content) ?: throw ApprovalStaleException()
        // 설정을 적지 않던 때(V30 전)의 승인은 쓰지 않고 다시 승인한다
        val approved = approvedScript(channelId, revision.id)
        val script = approved?.approval
        val scriptHash = scriptSubjectHash(script?.revision ?: revision, approvedEvidence.id)
        // 연결 묶음이 있는 대본의 승인은 근거 승인에 묶여 있다. 두 조회 사이에 근거를 다시 승인했으면 어긋난 짝을 내지 않는다
        if (script != null && script.subjectHash != scriptHash) throw ApprovalStaleException()
        // 대본도 함께 승인할 때만 지금 설정을 미리 본다. 버전과 실행 값은 같은 스냅샷에서 꺼낸다.
        val snapshot = approved?.settings
            ?: ApprovedProductionSettings(current.version, current.values, current.zoneId, current.usingDefaults)
        val settings = snapshot.values
        val scenes = sources.findScenes(channelId, revision.id)
        val appSpeech = settings.voiceSource == VoiceSource.APP_SPEECH
        val narration = if (appSpeech) findNarration(channelId, script) else null
        val generates = appSpeech && canGenerate
        val targets = ProductionTargets(
            topic = content.topic.target(),
            evidence = approvedEvidence.run { ApprovalTarget(topicId, researchRevision, subjectHash) },
            script = ApprovalTarget(revision.id, revision.revisionNo, scriptHash),
            production = productionTarget(revision, settings, scenes, narration?.reviewedTrackId),
        )
        return ProductionReview(
            content.topic, targets, approvedEvidence.id, script?.id,
            topicApprovalId = findApproval(channelId, FirstReviewSubject.TOPIC, targets.topic),
            productionApprovalId = findApproval(channelId, FirstReviewSubject.PRODUCTION, targets.production),
            settingsVersion = snapshot.version,
            voiceSource = settings.voiceSource, captionPresetId = settings.captionPresetId, narrationTrackId = narration?.trackId,
            scenes = scenes, generates = generates,
            problems = (productionProblems(content.topic, settings.voiceSource, scenes, generates) + narration?.problems.orEmpty())
                .sortedBy { it.sceneNo ?: 0 },
        )
    }

    /**
     * 커밋할 때까지 콘텐츠와 주제를 잠근다. 그 뒤에 읽은 [review] 로 주제와 제작의 결정을 적고 제작을 넣으면 순번이 겹치지 않고,
     * 넣은 제작이 그때의 대상과 맞는다. [ProductionReview.problems] 가 있으면 넣지 않는다. [findStop] 은 보지 않는다.
     * 근거 승인은 주제만 잠그고 주제는 여러 콘텐츠가 함께 쓰므로 둘 다 잠근다. 어디서나 이 순서로 잠근다.
     * 잠금을 기다리는 사이 커밋된 결정을 읽으려면 격리 수준이 `READ COMMITTED` 여야 한다. [findStop] 도 같다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lock(channelId: UUID, contentId: UUID) {
        val topicId = sources.lockContent(channelId, contentId) ?: throw ResourceNotFoundException()
        topics.lock(channelId, topicId) ?: throw ResourceNotFoundException()
    }

    /**
     * [production] 을 더 진행하지 못하는 이유. 지금도 유효하면 null.
     *
     * 커밋할 때까지 콘텐츠와 주제를 잠그므로, null 을 준 트랜잭션에서 결과를 저장하면 그 사이에 새 결정, 편집, 영상 교체가
     * 끼어들지 못한다. 근거의 만료와 원문을 새로 읽는 것은 잠금으로 막지 못한다. 작업 행도 잠그는 트랜잭션은 이것을 먼저 부른다.
     * 접수는 콘텐츠, 주제, 작업 순서로 잠그므로 거꾸로 잠그면 교착한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun findStop(production: Production): ProductionStop? {
        lock(production.channelId, production.contentId)
        return peekStop(production)
    }

    /** 잠그지 않는 [findStop]. 읽은 뒤에 바뀔 수 있어 보여 줄 때만 쓴다. */
    fun peekStop(production: Production): ProductionStop? {
        val channelId = production.channelId
        // 현재 revision 이 아니면 유효한 대본 승인도 없다
        val script = findScript(production) ?: return ProductionStop.APPROVAL_STALE
        val content = sources.findContent(channelId, production.contentId) ?: throw ResourceNotFoundException()
        val valid = productions.findCurrent(channelId, production.contentId)?.id == production.id &&
            content.topic.status.allowsContent &&
            findApproval(channelId, FirstReviewSubject.TOPIC, content.topic.target()) == production.approvals.topic &&
            findConfirmed(production, script) != null &&
            // 회차의 주장과 근거를 모두 읽으므로 마지막에 본다
            findEvidence(channelId, content)?.id == production.approvals.evidence
        return if (valid) null else ProductionStop.PRODUCTION_SUPERSEDED
    }

    /** 이 제작을 확인한 사람. [findStop] 이 null 을 준 트랜잭션에서 부른다. 그때는 이 제작의 승인이 마지막 결정이다. */
    fun findConfirmer(production: Production): UUID =
        checkNotNull(
            decisions.findLatest(production.channelId, FirstReviewSubject.PRODUCTION, production.revisionId)
                ?.takeIf { it.id == production.approvals.production },
        ) { "제작의 승인이 마지막 결정이 아닙니다" }.decidedBy

    private fun approvedScript(channelId: UUID, revisionId: UUID): ApprovedScript? {
        val approval = scripts.findEffective(channelId, revisionId) ?: return null
        return ApprovedScript(approval, approval.productionSettings ?: return null)
    }

    /** 같은 대본을 다시 승인해도 이전 제작에 새 승인의 설정을 끼워 넣지 않는다. */
    private fun findScript(production: Production): ApprovedScript? =
        approvedScript(production.channelId, production.revisionId)?.takeIf { it.approval.id == production.approvals.script }

    /** 음성은 승인에 묶이므로 [script] 가 없으면 계획도 없다. 계산만 하고 저장하지 않는다. */
    private fun findNarration(channelId: UUID, script: ScriptApproval?): Narration {
        fun missing(reason: String) = Narration(null, null, listOf(ProductionProblem(null, reason)))
        if (script == null) return missing("대본을 먼저 승인하고 음성을 만들어야 합니다")
        return try {
            // 음성이 빠진 줄이 있을 때 본 해시로, 나중에 생긴 듣지 않은 음성을 승인하지 못하게 한다
            narrations.findPlanned(channelId, script)
                ?.let { Narration(it.trackId, it.trackId.takeIf { _ -> it.voiced }, emptyList()) }
                ?: missing("승인한 대본을 지금 발음 사전으로 읽은 음성이 없습니다")
        } catch (rejected: NarrationPlanRejectedException) {
            Narration(
                null, null,
                rejected.problems.map { ProductionProblem(it.sceneSeq, it.lineNo?.let { no -> "줄 $no: " }.orEmpty() + it.reason) },
            )
        }
    }

    /**
     * 제작이 묶은 제작 승인이 마지막 결정이고 지금 대상을 본 대로 승인했으면 그때의 줄 계획. 아니면 null. 줄 계획은 제작에 따로 적지
     * 않는다. [approved] 로 저장한 트랙 가운데 승인의 해시를 내는 것이 확인한 트랙이라 다른 것으로 바꿀 수 없다.
     */
    private fun findConfirmed(production: Production, approved: ApprovedScript): Confirmed? {
        val script = approved.approval
        val settings = approved.settings.values
        val approval = decisions.findLatest(production.channelId, FirstReviewSubject.PRODUCTION, production.revisionId)
            ?.takeIf { it.id == production.approvals.production } ?: return null
        val scenes = findScenes(production)
        val appSpeech = settings.voiceSource == VoiceSource.APP_SPEECH
        val tracks = if (appSpeech) narrations.findTrackIds(production.channelId, script) else listOf(null)
        return tracks.map(::Confirmed).find { approval.approves(productionTarget(script.revision, settings, scenes, it.narrationTrackId)) }
    }

    /** 대본이 고정한 조사 회차의 유효한 근거 승인. 고정하지 않은 대본이면 마지막으로 결정한 회차를 본다. */
    private fun findEvidence(channelId: UUID, content: ReviewedContent): EvidenceDecision? {
        val topicId = content.topic.id
        val researchRevision = content.linkedResearch
            ?: evidenceDecisions.findLatest(channelId, topicId)?.researchRevision
            ?: return null
        return evidence.findEffective(channelId, topicId, researchRevision)
    }

    /** 대상의 마지막 결정이 [target] 을 본 대로 승인한 것이면 그 ID. */
    private fun findApproval(channelId: UUID, subject: FirstReviewSubject, target: ApprovalTarget): UUID? =
        decisions.findLatest(channelId, subject, target.id)?.takeIf { it.approves(target) }?.id

    private fun productionTarget(
        revision: RevisionSummary, settings: ProductionSettingsValues, scenes: List<ProductionScene>, narrationTrackId: UUID?,
    ) = ApprovalTarget(
        revision.id, revision.revisionNo,
        productionSubjectHash(revision.id, settings.voiceSource, settings.captionPresetId, scenes, narrationTrackId),
    )
}
