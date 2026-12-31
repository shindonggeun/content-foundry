package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.service.RevisionClaimLinks
import foundry.domainlayer.content.application.service.RevisionClaims
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimRef
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.NoClaimReason
import foundry.domainlayer.content.domain.model.claimPlaces
import foundry.domainlayer.content.domain.model.problems
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.VerificationStatus
import foundry.domainlayer.discovery.domain.model.verify
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * revision 하나의 문구마다 이은 주장과 [checkedAt] 의 판정. 저장하지 않고 읽을 때 계산한다. [setNo] 와 [researchRevision] 은 연결을
 * 저장한 적이 없으면 null 이다. [latestResearchRevision] 이 더 크면 연결이 지난 회차에 머물러 있어 근거를 승인할 수 없다.
 * [contentVersion] 은 묶음보다 먼저 읽은 버전이고 다음 저장이 If-Match 로 보낸다. [claims] 는 이은 주장만 회차의 순서대로 한 번씩 담는다.
 */
class ScriptClaims(
    val contentVersion: Int,
    val setNo: Int?,
    val researchRevision: Int?,
    val latestResearchRevision: Int?,
    val checkedAt: Instant,
    val claims: List<LinkedClaim>,
    val phrases: List<ScriptPhrase>,
)

/** 문구 하나. [noClaimReason] 이 null 이고 [claimIds] 도 비어 있으면 미연결이다. 둘이 함께 있지는 않다. */
class ScriptPhrase(val place: ClaimPlace, val noClaimReason: NoClaimReason?, val claimIds: List<UUID>)

class LinkedClaim(val subject: ClaimSubject, val status: VerificationStatus)

/**
 * 연결의 저장을 여는 설정. `approval-script-v3` 를 모르는 이전 worker 가 남아 있으면 정상 승인의 작업을 막거나 무효인 승인으로
 * 실행하므로, 모든 역할을 새 버전으로 바꾼 뒤에 켠다.
 */
class ClaimLinkSettings(val saveEnabled: Boolean)

/** 대본의 문구를 조사 회차의 주장에 잇는다. 저장과 상태는 content 가 맡고 여기서는 주장이 있는지와 지금의 판정을 본다. */
@Service
@Profile("api")
class ScriptClaimService(
    private val access: ChannelAccess,
    private val links: RevisionClaims,
    private val sealed: SealedResearchReader,
    private val research: ResearchReader,
    private val pages: ReadPages,
    private val settings: ClaimLinkSettings,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * 지난 revision 도 읽는다. 봉인한 회차와 저장한 묶음은 바뀌지 않으므로 나눠 읽어도 섞이지 않는다.
     * @throws ResourceNotFoundException revision 이 없거나 채널의 멤버가 아니다
     */
    fun get(actor: Actor, revisionId: UUID): ScriptClaims {
        val found = links.find(actor, revisionId)
        return found.check(found.set?.links?.let { sealed.find(found.research(it.researchRevision)) })
    }

    /**
     * [revisionId] 의 연결 전체를 [entries] 로 바꾼다. 나머지 규칙은 [RevisionClaims.replace] 와 같다.
     * [researchRevision] 이 가장 최근 회차인지는 보지 않는다. 지난 회차에 이은 대본은 근거를 승인할 수 없을 뿐이다.
     * @throws ResourceNotFoundException revision 이 없거나 채널의 멤버가 아니다
     * @throws ActionNotAllowedException 멤버지만 편집할 권한이 없다
     * @throws ContentStateConflictException 저장이 꺼져 있거나 새 revision 도 저장할 수 없는 상태다
     * @throws UnprocessableRequestException 봉인한 회차가 아니거나 저장할 수 없는 연결이다. 편집처럼 버전보다 먼저 본다
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 콘텐츠가 바뀌었거나 [revisionId] 가 현재 revision 이 아니다
     */
    @Transactional
    fun replace(
        actor: Actor,
        revisionId: UUID,
        expectedVersion: Int,
        researchRevision: Int,
        entries: List<ClaimEntry>,
        traceId: String,
    ): ScriptClaims {
        val found = links.find(actor, revisionId)
        val content = found.content
        access.require(actor, content.channelId, ChannelAction.EDIT_CONTENT)
        if (!settings.saveEnabled) throw ContentStateConflictException("주장 연결의 저장이 꺼져 있습니다. 운영자가 켜야 저장할 수 있습니다")
        val target = sealed.find(found.research(researchRevision))
        val problems = found.problems(target, entries)
        if (problems.isNotEmpty()) throw UnprocessableRequestException(problems.first(MAX_RESEARCH_PROBLEMS))
        links.replace(
            actor, content.channelId, content.id, revisionId, expectedVersion, researchRevision, entries, traceId,
        )
        return links.find(actor, revisionId).check(target)
    }

    private fun RevisionClaimLinks.research(number: Int) = ResearchRevision(content.channelId, content.topicId, number)

    /** 회차나 주장이 없으면 제약 위반으로만 드러나므로 저장하기 전에 받은 순서의 위치로 답한다. */
    private fun RevisionClaimLinks.problems(target: SealedResearch?, entries: List<ClaimEntry>): Map<String, String> = buildMap {
        val known = target?.pack?.claims?.mapTo(mutableSetOf()) { ClaimRef(it.subject.claimId, it.subject.version) }
        if (known == null) put("researchRevision", "이 주제에 저장한 조사 회차가 아닙니다")
        val misplaced = entries.problems(sceneCount)
        entries.forEachIndexed { index, (_, mark) ->
            val at = "entries/$index"
            val missing = known != null && mark is ClaimRef && mark !in known
            (misplaced[at] ?: "이 조사 회차에 없는 주장이거나 버전이 다릅니다".takeIf { missing })?.let { put(at, it) }
        }
    }

    /** [pinned] 는 묶음이 고정한 회차다. 묶음이 없으면 보지 않는다. */
    private fun RevisionClaimLinks.check(pinned: SealedResearch?): ScriptClaims {
        val now = clock.instant()
        val marks = set?.links?.entries.orEmpty().groupBy({ it.place }, { it.mark })
        val phrases = claimPlaces(sceneCount).map { place ->
            val mark = marks[place].orEmpty()
            ScriptPhrase(
                place, mark.filterIsInstance<NoClaimReason>().singleOrNull(), mark.filterIsInstance<ClaimRef>().map { it.claimId },
            )
        }
        val linked = phrases.flatMapTo(mutableSetOf()) { it.claimIds }
        val claims = pinned?.verdicts(now).orEmpty().filter { it.subject.claimId in linked }
        // 묶음보다 나중에 읽어 고정한 회차보다 작은 번호가 나오지 않는다
        val latest = research.latestRevision(content.channelId, content.topicId)
        return ScriptClaims(content.version, set?.setNo, set?.links?.researchRevision, latest, now, claims, phrases)
    }

    /** 근거를 승인할 때와 같은 판정이다. 봉인한 뒤 교체된 원문도 본다. */
    private fun SealedResearch.verdicts(now: Instant): List<LinkedClaim> {
        val current = pages.findCurrent(pack.revision.channelId, addresses())
        return pack.claims.zip(pack.verify(reviews, current, now).claims) { claim, verdict -> LinkedClaim(claim.subject, verdict.status) }
    }
}
