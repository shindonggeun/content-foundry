package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.RevisionClaimStore
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimLinks
import foundry.domainlayer.content.domain.model.ClaimSet
import foundry.domainlayer.content.domain.model.ClaimSetOrigin
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.claimLinksHash
import foundry.domainlayer.content.domain.model.problems
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * revision 하나의 지금 연결. [content] 는 지금의 콘텐츠라 지난 revision 이면 현재 revision 이 다르다. [set] 보다 먼저 읽은 것이라,
 * 그 버전으로 저장하면 [set] 뒤에 바뀐 연결을 모르고 덮지 않는다. [set] 이 null 이면 묶음을 붙인 적이 없다.
 */
class RevisionClaimLinks(val content: Content, val sceneCount: Int, val set: ClaimSet?)

/** 대본 문구와 조사 회차의 주장을 잇는다. 새 revision 으로 잇는 것은 [ContentService] 가 revision 을 저장하며 한다. */
@Service
class RevisionClaims(
    private val access: ChannelAccess,
    private val contents: ContentStore,
    private val claims: RevisionClaimStore,
    private val audit: AuditStore,
) {
    /**
     * 지난 revision 도 읽는다.
     * @throws ResourceNotFoundException revision 이 없거나 [actor] 가 채널의 멤버가 아니다
     */
    fun find(actor: Actor, revisionId: UUID): RevisionClaimLinks {
        val content = contents.findByRevisionAndMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()
        val sceneCount = contents.findSceneCount(content.channelId, revisionId) ?: throw ResourceNotFoundException()
        return RevisionClaimLinks(content, sceneCount, claims.findLatest(content.channelId, revisionId))
    }

    /**
     * [revisionId] 의 연결 전체를 [entries] 로 바꾸고 바뀐 콘텐츠를 돌려준다. revision 과 장면은 그대로지만 승인 해시가
     * 바뀌어 이전 승인은 무효가 된다. 비어 있으면 연결을 모두 지운다. 묶음은 0건으로 남으므로 그 뒤에도 근거 승인이 있어야 한다.
     *
     * 부르는 쪽이 [researchRevision] 이 봉인한 회차인지와 주장이 그 회차에 있는지 먼저 확인한다. 확인하지 않으면 제약 위반으로만
     * 드러난다.
     *
     * 지금 묶음과 같으면 상태와 관계없이 아무것도 쓰지 않는다. 다시 저장했다고 승인이 무효가 되지 않게 한다. 묶음이 없는데
     * [entries] 가 비었을 때도 같다. 0건 묶음을 만들면 이은 것 없이 근거 승인만 필요해지고 되돌릴 수 없다.
     * @throws ResourceNotFoundException 이 채널의 콘텐츠가 아니거나 [actor] 가 채널의 멤버가 아니다
     * @throws ActionNotAllowedException 멤버지만 편집할 권한이 없다
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 콘텐츠가 바뀌었거나 [revisionId] 가 현재 revision 이 아니다
     * @throws UnprocessableRequestException 저장할 수 없는 연결이다. 이름은 [entries] 의 위치다
     * @throws ContentStateConflictException 새 revision 도 저장할 수 없는 상태다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun replace(
        actor: Actor,
        channelId: UUID,
        contentId: UUID,
        revisionId: UUID,
        expectedVersion: Int,
        researchRevision: Int,
        entries: List<ClaimEntry>,
        traceId: String,
    ): Content {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        // 잠금을 기다리는 사이 역할이 바뀌었을 수 있다
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        val revision = content.currentRevision
        if (content.version != expectedVersion || revision?.id != revisionId) throw VersionConflictException()
        entries.problems(revision.sceneCount).let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
        if (revision.claims == null && entries.isEmpty()) return content
        val links = ClaimLinks(content.topicId, researchRevision, entries)
        // 해시에 주제와 회차가 들어 있어, 같으면 회차까지 같다
        if (revision.claims?.linksHash == claimLinksHash(links)) return content
        val state = content.state.afterNewRevision() ?: throw ContentStateConflictException(content.state)
        claims.append(content, links, ClaimSetOrigin.LINKED, actor.userId, traceId)
        contents.changeState(content, state)
        audit.record(AuditEvent(actor.userId, channelId, "REVISION_CLAIMS_SAVED", "CONTENT_REVISION", revisionId, traceId))
        return checkNotNull(contents.lock(channelId, contentId))
    }
}
