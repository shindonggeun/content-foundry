package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.application.port.out.ClaimPackReader
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimContent
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.DraftEvidence
import foundry.domainlayer.discovery.domain.model.ResearchDraft
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.hasPart
import foundry.domainlayer.discovery.domain.model.problems
import foundry.domainlayer.discovery.domain.model.quotable
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.global.error.UnprocessableRequestException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 근거를 찾을 범위. [conversationId] 에서 `seq` 가 [upToSeq] 인 답변까지 읽은 원문만 쓴다. */
class ReadScope(val conversationId: UUID, val upToSeq: Int)

/** 답변에서 읽은 주장을 주제의 다음 조사 회차로 저장한다. 원문을 다시 읽지 않고 저장된 본문과만 견준다. */
@Service
class ResearchRecorder(
    private val topics: TopicReader,
    private val research: ResearchReader,
    private val packs: ClaimPackReader,
    private val writer: ClaimPackWriter,
    private val pages: ReadPages,
) {
    /**
     * 권한과 멱등은 부르는 쪽이 같은 트랜잭션에서 확인한다.
     *
     * @throws UnprocessableRequestException 저장할 수 없는 주장이거나, 근거가 읽은 원문에 없거나, 이 채널의 주제가 아니거나, 보류하거나
     *   반려한 주제다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(channelId: UUID, topicId: UUID, draft: ResearchDraft, scope: ReadScope): ClaimPack {
        draft.problems().let { found ->
            if (found.isNotEmpty()) throw UnprocessableRequestException(found.mapKeys { (path, _) -> "answer/$path" })
        }
        // 원문 버전은 바뀌지 않으므로 주제를 잠그기 전에 견준다
        val versions = findSources(channelId, draft, scope)
        // 주제를 잠근 뒤에 최근 회차를 읽어야 동시에 저장한 회차의 번호가 겹치거나 비지 않는다
        // 다른 채널의 주제인지 없는 주제인지 구분하지 않는다(ADR-020)
        val topic = topics.lock(channelId, topicId)
            ?: throw UnprocessableRequestException(mapOf("topicId" to "이 채널의 주제가 아닙니다"))
        if (!topic.status.allowsContent) {
            throw UnprocessableRequestException(mapOf("topicId" to "보류하거나 반려한 주제입니다"))
        }
        val latest = research.latestRevision(channelId, topicId)
        val known = latest?.let { packs.find(ResearchRevision(channelId, topicId, it)) }?.claims.orEmpty()
            .associate { it.subject.content() to it.subject }
        val claims = draft.claims.map { claim ->
            val subject = known[claim.content] ?: claim.content.toNewSubject()
            Claim(subject, claim.evidence.map { it.toEvidence(versions) })
        }
        val pack = ClaimPack(ResearchRevision(channelId, topicId, (latest ?: 0) + 1), claims)
        // 검토 기록은 사람이 원문을 본 뒤에 생긴다. 원문 버전의 원천은 한 번 적으면 바꿀 수 없어 여기서 추측해 적지 않는다
        writer.save(pack, emptyList())
        return pack
    }

    /** 인용한 주소마다 읽어 둔 원문 버전. 하나라도 읽지 않았거나 인용이 본문에 없으면 저장하지 않는다. */
    private fun findSources(channelId: UUID, draft: ResearchDraft, scope: ReadScope): Map<WebUrl, UUID> {
        val cited = draft.claims.flatMapIndexed { claimNo, claim ->
            claim.evidence.mapIndexed { evidenceNo, item -> "answer/claims/$claimNo/evidence/$evidenceNo" to item }
        }
        val versions = pages.findLatest(scope.conversationId, scope.upToSeq, cited.mapNotNull { it.second.address }.toSet())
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
