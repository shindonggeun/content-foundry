package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.discovery.application.port.out.TopicCandidateStore
import foundry.domainlayer.discovery.domain.model.CandidatePosition
import foundry.domainlayer.discovery.domain.model.CandidateStateConflictException
import foundry.domainlayer.discovery.domain.model.CandidateStatus
import foundry.domainlayer.discovery.domain.model.NewSignal
import foundry.domainlayer.discovery.domain.model.Signal
import foundry.domainlayer.discovery.domain.model.TopicCandidate
import foundry.domainlayer.discovery.domain.model.parseCandidateCsv
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.domainlayer.topic.domain.model.NewTopic
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

private const val MAX_SIGNALS = 50

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class CandidatePage(val items: List<TopicCandidate>, val next: CandidatePosition?)

class CandidateDetail(val candidate: TopicCandidate, val signals: List<Signal>)

/** [merged] 는 이미 있던 후보에 묶인 행의 수다. */
class ImportedCandidates(val created: Int, val merged: Int)

@Service
class TopicCandidateService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val candidates: TopicCandidateStore,
    private val recorder: CandidateRecorder,
    private val topics: TopicStore,
    private val audit: AuditStore,
) {
    /** 이미 있는 질문이면 그 후보에 신호만 더한다. [respond] 는 후보와 새로 만들었는지를 받는다. */
    @Transactional
    fun add(
        actor: Actor,
        channelId: UUID,
        signal: NewSignal,
        request: IdempotentRequest,
        traceId: String,
        respond: (TopicCandidate, Boolean) -> StoredResponse,
    ): StoredResponse {
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val recorded = recorder.record(channelId, listOf(signal)).single()
            val candidate = candidates.lock(recorded.candidateId)
            val action = if (recorded.created) "TOPIC_CANDIDATE_CREATED" else "TOPIC_CANDIDATE_MERGED"
            record(actor, candidate, action, traceId)
            respond(candidate, recorded.created)
        }
    }

    /** 한 행이라도 틀리면 아무것도 쓰지 않는다. */
    @Transactional
    fun importCsv(
        actor: Actor,
        channelId: UUID,
        csv: String,
        request: IdempotentRequest,
        traceId: String,
        respond: (ImportedCandidates) -> StoredResponse,
    ): StoredResponse {
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val signals = parseCandidateCsv(csv, actor.userId)
            val created = recorder.record(channelId, signals).count { it.created }
            val imported = ImportedCandidates(created, merged = signals.size - created)
            val counts = mapOf("created" to "$created", "merged" to "${imported.merged}")
            audit.record(
                AuditEvent(actor.userId, channelId, "TOPIC_CANDIDATES_IMPORTED", "CHANNEL", channelId, traceId, counts),
            )
            respond(imported)
        }
    }

    fun list(
        actor: Actor, channelId: UUID, status: CandidateStatus?, after: CandidatePosition?, limit: Int,
    ): CandidatePage {
        access.require(actor, channelId, ChannelAction.VIEW)
        val found = candidates.findByChannel(channelId, status, after, limit + 1)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return CandidatePage(items, last?.let { CandidatePosition(it.rankPoints, it.createdAt, it.id) })
    }

    fun get(actor: Actor, candidateId: UUID): CandidateDetail =
        CandidateDetail(find(actor, candidateId), candidates.findSignals(candidateId, MAX_SIGNALS))

    /** 사람의 선택은 확인을 기다리는 수로 막지 않는다. */
    @Transactional
    fun select(
        actor: Actor, candidateId: UUID, request: IdempotentRequest, traceId: String, respond: (TopicCandidate) -> StoredResponse,
    ): StoredResponse = decide(actor, candidateId, "TOPIC_CANDIDATE_SELECTED", request, traceId, respond) { candidate ->
        if (candidate.status != CandidateStatus.OPEN && candidate.status != CandidateStatus.HOLD) {
            conflict("고르지 않은 후보나 보류한 후보만 선택할 수 있습니다")
        }
        candidates.select(candidateId, topics.insertFrom(candidate), selectedBy = actor.userId, runId = null)
    }

    /** 제외한 후보를 되돌릴 때도 쓴다. */
    @Transactional
    fun hold(
        actor: Actor, candidateId: UUID, request: IdempotentRequest, traceId: String, respond: (TopicCandidate) -> StoredResponse,
    ): StoredResponse = decide(actor, candidateId, "TOPIC_CANDIDATE_HELD", request, traceId, respond) { candidate ->
        val returnable = candidate.status == CandidateStatus.REJECTED && candidate.topicId == null
        if (candidate.status != CandidateStatus.OPEN && !returnable) {
            conflict("고르지 않은 후보나 주제가 된 적 없는 제외한 후보만 보류할 수 있습니다")
        }
        candidates.changeStatus(candidateId, CandidateStatus.HOLD)
    }

    /** 고른 후보는 주제에 콘텐츠가 없을 때만 제외하고, 주제도 함께 반려한다. */
    @Transactional
    fun reject(
        actor: Actor, candidateId: UUID, request: IdempotentRequest, traceId: String, respond: (TopicCandidate) -> StoredResponse,
    ): StoredResponse = decide(actor, candidateId, "TOPIC_CANDIDATE_REJECTED", request, traceId, respond) { candidate ->
        if (candidate.status == CandidateStatus.REJECTED) conflict("이미 제외한 후보입니다")
        if (candidate.topicId != null && !topics.rejectUnused(candidate.topicId)) {
            conflict("이미 콘텐츠를 만든 주제입니다")
        }
        candidates.changeStatus(candidateId, CandidateStatus.REJECTED)
    }

    /** 권한을 확인하고 [change] 를 한 번만 커밋한다. 판정은 잠근 행으로만 한다. */
    private fun decide(
        actor: Actor,
        candidateId: UUID,
        action: String,
        request: IdempotentRequest,
        traceId: String,
        respond: (TopicCandidate) -> StoredResponse,
        change: (TopicCandidate) -> TopicCandidate,
    ): StoredResponse {
        val channelId = find(actor, candidateId).channelId
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val before = candidates.lock(candidateId)
            val changed = change(before)
            record(actor, changed, action, traceId, mapOf("from" to before.status.name))
            respond(changed)
        }
    }

    private fun find(actor: Actor, candidateId: UUID) =
        candidates.findByMember(candidateId, actor.userId) ?: throw ResourceNotFoundException()

    private fun conflict(message: String): Nothing = throw CandidateStateConflictException(message)

    private fun record(
        actor: Actor, candidate: TopicCandidate, action: String, traceId: String, details: Map<String, String> = emptyMap(),
    ) = audit.record(
        AuditEvent(actor.userId, candidate.channelId, action, "TOPIC_CANDIDATE", candidate.id, traceId, details),
    )
}

/** 고른 후보를 주제로 만든다. 고른 것이지 주제 승인은 아니다(ADR-027). */
internal fun TopicStore.insertFrom(candidate: TopicCandidate): UUID = insert(
    UUID.randomUUID(), candidate.channelId, NewTopic(candidate.question, candidate.memo), TopicStatus.TRIAGED,
).id
