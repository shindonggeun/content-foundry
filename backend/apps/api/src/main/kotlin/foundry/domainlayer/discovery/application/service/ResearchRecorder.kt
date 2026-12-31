package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimContent
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.DraftEvidence
import foundry.domainlayer.discovery.domain.model.ResearchDraft
import foundry.domainlayer.discovery.domain.model.evidenceCountProblem
import foundry.domainlayer.discovery.domain.model.hasPart
import foundry.domainlayer.discovery.domain.model.problems
import foundry.domainlayer.discovery.domain.model.quotable
import foundry.domainlayer.discovery.domain.model.withRefutations
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.error.UnprocessableRequestException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 근거를 찾을 범위. [conversationId] 에서 `seq` 가 [seqs] 안인 답변이 읽은 원문만 쓴다. */
class ReadScope(val conversationId: UUID, val seqs: IntRange)

/** 저장한 회차. [carriedEvidenceCount] 는 답변에 없어 직전 회차에서 이어 붙인 반박 근거의 수다. */
class RecordedResearch(val pack: ClaimPack, val carriedEvidenceCount: Int)

/** 답변에서 읽은 주장을 주제의 다음 조사 회차로 저장한다. 원문을 다시 읽지 않고 저장된 본문과만 견준다. */
@Service
class ResearchRecorder(private val revisions: ResearchRevisions, private val pages: ReadPages) {
    /**
     * 권한과 멱등은 부르는 쪽이 같은 트랜잭션에서 확인한다.
     *
     * @throws UnprocessableRequestException 저장할 수 없는 주장이거나, 근거가 읽은 원문에 없거나, 이어 붙인 반박 근거까지 더하면
     *   근거가 너무 많거나, 이 채널의 주제가 아니거나, 보류하거나 반려한 주제다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(channelId: UUID, topicId: UUID, draft: ResearchDraft, scope: ReadScope): RecordedResearch {
        draft.problems().let { found ->
            if (found.isNotEmpty()) throw UnprocessableRequestException(found.mapKeys { (path, _) -> "answer/$path" })
        }
        // 원문 버전은 바뀌지 않으므로 잠그지 않고 견준다. 조사 작업은 주제를 이미 잠그고 온다
        val versions = findSources(channelId, draft, scope)
        // 다른 채널의 주제인지 없는 주제인지 구분하지 않는다(ADR-020)
        val topic = revisions.lock(channelId, topicId)
            ?: throw UnprocessableRequestException(mapOf("topicId" to "이 채널의 주제가 아닙니다"))
        val latest = revisions.latest(topic)
        val claims = draft.continuing(latest, versions)
        // 답변이 적은 관계는 검토가 아니다. 새 검토 기록은 만들지 않고 같은 근거를 사람이 검토한 것만 이어진다
        val pack = revisions.append(latest, claims)
        return RecordedResearch(pack, claims.sumOf { it.evidence.size } - draft.claims.sumOf { it.evidence.size })
    }

    /** 직전 회차와 같은 주장은 ID 를 이어 쓰고, 풀리지 않은 반박 근거를 유지한다. */
    private fun ResearchDraft.continuing(latest: LatestResearch, versions: Map<WebUrl, UUID>): List<Claim> {
        val known = latest.pack?.claims.orEmpty().associateBy { it.subject.content() }
        val tooMany = mutableMapOf<String, String>()
        val continued = claims.mapIndexed { index, claim ->
            val cited = claim.evidence.map { it.toEvidence(versions) }
            val previous = known[claim.content]
            val evidence = previous?.withRefutations(cited, latest.reviews) ?: cited
            evidenceCountProblem(evidence.size)?.let {
                tooMany["answer/claims/$index/evidence"] = "직전 회차의 반박 근거 ${evidence.size - cited.size}개를 이어 붙이면 너무 많습니다. $it"
            }
            (previous?.subject ?: claim.content.toNewSubject()) to evidence
        }
        if (tooMany.isNotEmpty()) throw UnprocessableRequestException(tooMany.first(MAX_RESEARCH_PROBLEMS))
        return continued.map { (subject, evidence) -> Claim(subject, evidence) }
    }

    /** 인용한 주소마다 읽어 둔 원문 버전. 하나라도 읽지 않았거나 인용이 본문에 없으면 저장하지 않는다. */
    private fun findSources(channelId: UUID, draft: ResearchDraft, scope: ReadScope): Map<WebUrl, UUID> {
        val cited = draft.claims.flatMapIndexed { claimNo, claim ->
            claim.evidence.mapIndexed { evidenceNo, item -> "answer/claims/$claimNo/evidence/$evidenceNo" to item }
        }
        val versions = pages.findLatest(scope.conversationId, scope.seqs, cited.mapNotNull { it.second.address }.toSet())
        val missing = mutableMapOf<String, String>()
        cited.groupBy { it.second.address }.forEach { (address, quotes) ->
            val version = versions[address]
            // 본문은 하나씩만 들고 견준다
            val body = version?.let { quotable(pages.body(channelId, it)) }
            quotes.forEach { (at, item) ->
                if (body == null) missing["$at/url"] = "이 대화에서 읽은 원문이 아닙니다"
                else if (!body.hasPart(quotable(item.quote))) missing["$at/quote"] = "저장된 원문에서 찾지 못했습니다"
            }
        }
        if (missing.isEmpty()) return versions
        val inOrder = cited.flatMap { (at, _) -> listOf("$at/url", "$at/quote") }.filter { it in missing }
        throw UnprocessableRequestException(inOrder.take(MAX_RESEARCH_PROBLEMS).associateWith(missing::getValue))
    }

    private fun DraftEvidence.toEvidence(versions: Map<WebUrl, UUID>): ClaimEvidence {
        val url = checkNotNull(address)
        return ClaimEvidence(versions.getValue(url), locator = quote, relation, url.value)
    }

    private fun ClaimSubject.content() = ClaimContent(statement, scope, type)

    private fun ClaimContent.toNewSubject() = ClaimSubject(UUID.randomUUID(), version = 1, statement, scope, type)
}
