package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimContent
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.DraftClaim
import foundry.domainlayer.discovery.domain.model.DraftEvidence
import foundry.domainlayer.discovery.domain.model.DraftProblem
import foundry.domainlayer.discovery.domain.model.DraftProblemCode
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchDraft
import foundry.domainlayer.discovery.domain.model.claimsNotIn
import foundry.domainlayer.discovery.domain.model.evidenceCountProblem
import foundry.domainlayer.discovery.domain.model.hasPart
import foundry.domainlayer.discovery.domain.model.problems
import foundry.domainlayer.discovery.domain.model.quotable
import foundry.domainlayer.discovery.domain.model.restoredFrom
import foundry.domainlayer.discovery.domain.model.unsupportedFacts
import foundry.domainlayer.discovery.domain.model.withRefutations
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.topic.domain.model.Topic
import foundry.global.error.UnprocessableRequestException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 근거를 찾을 범위. [conversationId] 에서 `seq` 가 [seqs] 안인 답변이 읽은 원문만 쓴다. */
class ReadScope(val conversationId: UUID, val seqs: IntRange)

/** 저장한 회차. [carriedEvidenceCount] 는 답변에 없어 직전 회차에서 이어 붙인 반박 근거의 수다. */
class RecordedResearch(val pack: ClaimPack, val carriedEvidenceCount: Int)

/** 저장할 수 있는지 확인한 주장. [problems] 가 비었을 때만 저장한다. 같은 트랜잭션에서만 쓴다. */
class InspectedResearch internal constructor(
    internal val draft: ResearchDraft,
    val problems: List<DraftProblem>,
    internal val latest: LatestResearch? = null,
    internal val claims: List<Claim> = emptyList(),
)

/** 답변에서 읽은 주장을 주제의 다음 조사 회차로 저장한다. 원문을 다시 읽지 않고 저장된 본문과만 견준다. */
@Service
class ResearchRecorder(private val revisions: ResearchRevisions, private val pages: ReadPages) {
    /**
     * 사람이 고른 답변을 저장한다. 지지하는 근거가 없는 사실도 받는다. 권한과 멱등은 부르는 쪽이 같은 트랜잭션에서 확인한다.
     *
     * @throws UnprocessableRequestException 저장할 수 없는 주장이거나, 근거가 읽은 원문에 없거나, 이어 붙인 반박 근거까지 더하면
     *   근거가 너무 많거나, 이 채널의 주제가 아니거나, 보류하거나 반려한 주제다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(channelId: UUID, topicId: UUID, draft: ResearchDraft, scope: ReadScope): RecordedResearch {
        draft.problems().reject()
        // 원문 버전은 바뀌지 않으므로 잠그지 않고 견준다
        val sources = findSources(channelId, draft.evidence(), scope)
        sources.problemsIn(draft).reject()
        // 다른 채널의 주제인지 없는 주제인지 구분하지 않는다(ADR-020)
        val topic = revisions.lock(channelId, topicId)
            ?: throw UnprocessableRequestException(mapOf("topicId" to "이 채널의 주제가 아닙니다"))
        val continued = draft.continuing(revisions.latest(topic), sources.versions)
        continued.problems.reject()
        return save(continued)
    }

    /**
     * 조사 작업이 저장하기 전에 [draft] 의 문제를 모두 찾는다. 지지하는 근거가 없는 사실도 문제다. 저장하거나 고치지 않는다.
     * [topic] 은 이 트랜잭션에서 잠갔고 내용을 바꿀 수 있는 주제다.
     *
     * [draft] 가 다시 쓴 답변이면 [first] 는 처음 조사한 답변이다. 그 답변에 없는 주장도 문제이고, 빠진 반박은 되돌려 놓고 본다.
     *
     * 직전 회차의 반박 근거를 이어 붙여 넘치는 것은 다른 문제가 없을 때만 찾는다. 답변과 원문 버전은 바뀌지 않고, 이어 붙일 반박
     * 근거가 바뀌면 회차도 바뀐다. 그래서 주제의 최근 회차가 같으면 언제 다시 찾아도 같다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun inspect(topic: Topic, draft: ResearchDraft, scope: ReadScope, first: ResearchDraft? = null): InspectedResearch {
        val refuting = first?.evidence().orEmpty().filter { it.relation == EvidenceRelation.REFUTES }
        val sources = findSources(topic.channelId, draft.evidence() + refuting, scope)
        val checked = if (first == null) draft else draft.restoredFrom(first, sources::confirms)
        val problems = checked.problems() + checked.unsupportedFacts() + sources.problemsIn(checked) +
            first?.let(checked::claimsNotIn).orEmpty()
        if (problems.isEmpty()) return checked.continuing(revisions.latest(topic), sources.versions)
        return InspectedResearch(checked, problems.sortedWith(compareBy({ it.claim }, { it.evidence ?: -1 }, { it.code })))
    }

    /** [inspected] 는 이 트랜잭션에서 확인했고 문제가 없다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun save(inspected: InspectedResearch): RecordedResearch {
        check(inspected.problems.isEmpty()) { "문제가 ${inspected.problems.size}개 남은 주장입니다" }
        // 답변이 적은 관계는 검토가 아니다. 새 검토 기록은 만들지 않고 같은 근거를 사람이 검토한 것만 이어진다
        val pack = revisions.append(checkNotNull(inspected.latest), inspected.claims)
        val written = inspected.draft.claims.sumOf { it.evidence.size }
        return RecordedResearch(pack, carriedEvidenceCount = pack.claims.sumOf { it.evidence.size } - written)
    }

    private fun List<DraftProblem>.reject() {
        if (isEmpty()) return
        throw UnprocessableRequestException(take(MAX_RESEARCH_PROBLEMS).byPath().mapKeys { (path, _) -> "answer/$path" })
    }

    /** 직전 회차와 같은 주장은 ID 를 이어 쓰고, 풀리지 않은 반박 근거를 유지한다. */
    private fun ResearchDraft.continuing(latest: LatestResearch, versions: Map<WebUrl, UUID>): InspectedResearch {
        val known = latest.pack?.claims.orEmpty().associateBy { it.subject.content() }
        val tooMany = mutableListOf<DraftProblem>()
        val continued = claims.mapIndexed { index, claim ->
            val cited = claim.evidence.map { it.toEvidence(versions) }
            val previous = known[claim.content]
            val evidence = previous?.withRefutations(cited, latest.reviews) ?: cited
            evidenceCountProblem(evidence.size)?.let {
                val reason = "직전 회차의 반박 근거 ${evidence.size - cited.size}개를 이어 붙이면 너무 많습니다. $it"
                tooMany += DraftProblem(DraftProblemCode.EVIDENCE_TOO_MANY, index, evidence = null, reason)
            }
            (previous?.subject ?: claim.content.toNewSubject()) to evidence
        }
        if (tooMany.isNotEmpty()) return InspectedResearch(this, tooMany)
        return InspectedResearch(this, emptyList(), latest, continued.map { (subject, evidence) -> Claim(subject, evidence) })
    }

    private fun ResearchDraft.evidence(): List<DraftEvidence> = claims.flatMap(DraftClaim::evidence)

    /** 읽어 둔 원문의 주소마다 그 버전과, 그 본문에 없는 인용. */
    private class Sources(val versions: Map<WebUrl, UUID>, private val missing: Set<DraftEvidence>) {
        /** 읽은 원문에 있는 인용이다. */
        fun confirms(item: DraftEvidence): Boolean = item.quoteProblem == null && item.address in versions && item !in missing

        fun problemsIn(draft: ResearchDraft): List<DraftProblem> = draft.claims.flatMapIndexed { claimNo, claim ->
            claim.evidence.mapIndexedNotNull { evidenceNo, item ->
                fun problem(code: DraftProblemCode, reason: String) = DraftProblem(code, claimNo, evidenceNo, reason)
                when {
                    item.address != null && item.address !in versions ->
                        problem(DraftProblemCode.SOURCE_NOT_READ, "이 대화에서 읽은 원문이 아닙니다")
                    item in missing -> problem(DraftProblemCode.QUOTE_NOT_FOUND, "저장된 원문에서 찾지 못했습니다")
                    else -> null
                }
            }
        }
    }

    private fun findSources(channelId: UUID, cited: List<DraftEvidence>, scope: ReadScope): Sources {
        val versions = pages.findLatest(scope.conversationId, scope.seqs, cited.mapNotNull { it.address }.toSet())
        val missing = mutableSetOf<DraftEvidence>()
        cited.filter { it.address in versions }.groupBy { it.address }.forEach { (address, quotes) ->
            // 본문은 하나씩만 들고 견준다
            val body = quotable(pages.body(channelId, versions.getValue(checkNotNull(address))))
            missing += quotes.filter { it.comparable?.let(body::hasPart) == false }
        }
        return Sources(versions, missing)
    }

    private fun DraftEvidence.toEvidence(versions: Map<WebUrl, UUID>): ClaimEvidence {
        val url = checkNotNull(address)
        return ClaimEvidence(versions.getValue(url), locator = quote, relation, url.value)
    }

    private fun ClaimSubject.content() = ClaimContent(statement, scope, type)

    private fun ClaimContent.toNewSubject() = ClaimSubject(UUID.randomUUID(), version = 1, statement, scope, type)
}
