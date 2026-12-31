package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.RevisionClaimStore
import foundry.domainlayer.content.domain.model.ClaimSetOrigin
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentPosition
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.Revision
import foundry.domainlayer.content.domain.model.RevisionDiff
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSource
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.carryClaims
import foundry.domainlayer.content.domain.model.contentHash
import foundry.domainlayer.content.domain.model.diffTo
import foundry.domainlayer.content.domain.model.problems
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class ContentPage(val items: List<Content>, val next: ContentPosition?)

@Service
class ContentService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val topics: TopicStore,
    private val contents: ContentStore,
    private val claims: RevisionClaimStore,
    private val audit: AuditStore,
) {
    /** 주제의 콘텐츠를 revision 없이 만든다. 한 주제에 여러 개를 만들 수 있고, 재전송은 멱등 키가 막는다. */
    @Transactional
    fun create(
        actor: Actor,
        topicId: UUID,
        request: IdempotentRequest,
        traceId: String,
        respond: (Content) -> StoredResponse,
    ): StoredResponse {
        val channelId = topics.findByMember(topicId, actor.userId)?.channelId ?: throw ResourceNotFoundException()
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val content = contents.insert(UUID.randomUUID(), topicId, ContentState.DRAFT)
                ?: throw UnprocessableRequestException(mapOf("topicId" to "보류하거나 반려한 주제입니다"))
            audit.record(AuditEvent(actor.userId, channelId, "CONTENT_CREATED", "CONTENT", content.id, traceId))
            respond(content)
        }
    }

    fun get(actor: Actor, contentId: UUID): Content =
        contents.findByMember(contentId, actor.userId) ?: throw ResourceNotFoundException()

    fun getRevision(actor: Actor, contentId: UUID, revisionNo: Int): Revision =
        contents.findRevisionByMember(contentId, revisionNo, actor.userId) ?: throw ResourceNotFoundException()

    fun diff(actor: Actor, contentId: UUID, fromNo: Int, toNo: Int): RevisionDiff =
        getRevision(actor, contentId, fromNo).diffTo(getRevision(actor, contentId, toNo))

    fun list(
        actor: Actor,
        channelId: UUID,
        state: ContentState?,
        after: ContentPosition?,
        limit: Int,
        archived: Boolean = false,
        q: String? = null,
    ): ContentPage {
        access.require(actor, channelId, ChannelAction.VIEW)
        val found = contents.findByChannel(channelId, state, after, limit + 1, archived, q)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return ContentPage(items, last?.let { ContentPosition(it.createdAt, it.id) })
    }

    /**
     * 편집할 수 있는 콘텐츠인지 본다. 본문을 읽기 전에 부르고, 읽는 동안 권한이 회수될 수 있어 [edit] 도 다시 확인한다.
     * @throws ResourceNotFoundException 콘텐츠가 없거나 채널의 멤버가 아니다
     */
    fun requireEditable(actor: Actor, contentId: UUID): Content =
        get(actor, contentId).also { access.require(actor, it.channelId, ChannelAction.EDIT_CONTENT) }

    /** 제목과 장면 전체를 [draft] 로 바꾼다. 거절하는 이유는 [addRevision] 과 같다. */
    @Transactional
    fun edit(actor: Actor, contentId: UUID, expectedVersion: Int, draft: RevisionDraft, traceId: String): Content {
        val channelId = requireEditable(actor, contentId).channelId
        return addRevision(channelId, contentId, expectedVersion, draft, actor.userId, traceId)
    }

    /**
     * 새 revision 을 저장하고 바뀐 콘텐츠를 돌려준다. 권한과 멱등은 부르는 쪽이 같은 트랜잭션에서 먼저 확인한다.
     *
     * 현재 revision 과 내용이 같으면 [source] 도 남기지 않고 아무것도 쓰지 않는다. 다시 저장했다고 이전 승인이
     * 무효가 되지 않게 한다. 현재 revision 에 연결 묶음이 있으면 글자가 그대로인 문구의 연결을 새 revision 에 잇는다.
     * @throws UnprocessableRequestException 저장할 수 없는 내용이다
     * @throws ResourceNotFoundException 이 채널의 콘텐츠가 아니거나, 연결을 이을 때 [actorId] 가 채널의 멤버가 아니다
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 콘텐츠가 바뀌었다
     * @throws ContentStateConflictException 새 revision 을 저장할 수 없는 상태다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun addRevision(
        channelId: UUID,
        contentId: UUID,
        expectedVersion: Int,
        draft: RevisionDraft,
        actorId: UUID,
        traceId: String,
        source: RevisionSource? = null,
    ): Content {
        draft.problems().let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
        return append(lock(channelId, contentId, expectedVersion), draft, actorId, traceId, source, replacedSeq = null)
    }

    /**
     * 현재 revision 의 장면 하나를 [scene] 으로 통째로 바꾼 새 revision 을 저장한다. 제목과 나머지 장면은 저장된 글자
     * 그대로 옮긴다. 장면의 ID 는 revision 마다 달라, 지난 revision 을 보고 고른 장면은 거절된다.
     *
     * 나머지 규칙은 [addRevision] 과 같다.
     * @throws UnprocessableRequestException 저장할 수 없는 장면이거나 [sceneId] 가 현재 revision 의 장면이 아니다
     * @throws ResourceNotFoundException 이 채널의 콘텐츠가 아니거나 [actorId] 가 채널의 멤버가 아니다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun replaceScene(
        channelId: UUID,
        contentId: UUID,
        expectedVersion: Int,
        sceneId: UUID,
        scene: SceneDraft,
        actorId: UUID,
        traceId: String,
        source: RevisionSource,
    ): Content {
        scene.problems().let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
        val content = lock(channelId, contentId, expectedVersion)
        val current = content.currentRevision?.let {
            contents.findRevisionByMember(contentId, it.revisionNo, actorId) ?: throw ResourceNotFoundException()
        }
        val replaced = current?.scenes?.find { it.id == sceneId }
            ?: throw UnprocessableRequestException(mapOf("sceneId" to "현재 revision 의 장면이 아닙니다"))
        val scenes = current.scenes.map { if (it.id == sceneId) scene else it.content }
        val draft = RevisionDraft(current.summary.title, scenes)
        return append(content, draft, actorId, traceId, source, replaced.seq)
    }

    private fun lock(channelId: UUID, contentId: UUID, expectedVersion: Int): Content {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        if (content.version != expectedVersion) throw VersionConflictException()
        return content
    }

    private fun append(
        content: Content,
        draft: RevisionDraft,
        actorId: UUID,
        traceId: String,
        source: RevisionSource?,
        replacedSeq: Int?,
    ): Content {
        val hash = contentHash(draft)
        if (content.currentRevision?.contentHash == hash) return content
        val state = content.state.afterNewRevision() ?: throw ContentStateConflictException(content.state)
        val saved = contents.appendRevision(content, draft, hash, state, source, replacedSeq)
        val updated = if (content.currentRevision?.claims == null) saved else carry(content, saved, draft, actorId, traceId)
        val revisionId = checkNotNull(updated.currentRevision).id
        audit.record(
            AuditEvent(actorId, content.channelId, "CONTENT_REVISION_CREATED", "CONTENT_REVISION", revisionId, traceId),
        )
        return updated
    }

    /**
     * [before] 의 연결을 방금 저장한 [saved] 에 잇는다. 이은 것이 없어도 묶음은 만든다. 만들지 않으면 연결이 있던 대본의
     * 다음 revision 이 연결을 보지 않은 승인 해시로 돌아간다. 새 묶음까지 담은 값을 다시 읽어 돌려준다.
     */
    private fun carry(before: Content, saved: Content, draft: RevisionDraft, actorId: UUID, traceId: String): Content {
        val summary = checkNotNull(before.currentRevision)
        val links = checkNotNull(claims.findLatest(before.channelId, summary.id)).links
        val previous = contents.findRevisionByMember(before.id, summary.revisionNo, actorId) ?: throw ResourceNotFoundException()
        val carried = carryClaims(links, RevisionDraft(summary.title, previous.scenes.map { it.content }), draft)
        claims.append(saved, carried, ClaimSetOrigin.CARRIED, actorId, traceId)
        return checkNotNull(contents.lock(before.channelId, before.id))
    }
}
