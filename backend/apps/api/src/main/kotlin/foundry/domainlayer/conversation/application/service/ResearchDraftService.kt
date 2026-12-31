package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.domain.model.AnswerInProgressException
import foundry.domainlayer.conversation.domain.model.Conversation
import foundry.domainlayer.discovery.application.service.ReadScope
import foundry.domainlayer.discovery.application.service.ResearchRecorder
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

class ResearchPick(val messageId: UUID, val topicId: UUID)

/** 저장한 조사 회차와 그 안의 개수. [carriedEvidenceCount] 는 [evidenceCount] 가운데 직전 회차에서 이어 붙인 반박 근거다. */
class SavedResearch(
    val topicId: UUID,
    val researchRevision: Int,
    val claimCount: Int,
    val evidenceCount: Int,
    val carriedEvidenceCount: Int,
)

/**
 * 사람이 고른 답변의 주장과 인용을 주제의 새 조사 회차로 저장한다(ADR-072). 답변은 데이터로만 읽고 그 안의 지시를 따르지 않는다.
 * 공급사와 검색을 부르지 않고 작업, 승인, 새 검토를 만들지 않으며 주제의 상태와 대화도 바꾸지 않는다.
 */
@Service
@Profile("api")
class ResearchDraftService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val transactions: TransactionOperations,
    private val conversations: ConversationStore,
    private val contents: ContentService,
    private val research: ResearchRecorder,
    private val audit: AuditStore,
) {
    /**
     * 대화를 만든 사람이 아니어도 된다.
     *
     * @throws ResourceNotFoundException 대화가 없거나 채널의 멤버가 아니다
     * @throws ActionNotAllowedException 편집할 수 있는 역할이 아니다
     * @throws UnprocessableRequestException 고른 메시지, 주제나 답변 속의 주장을 쓸 수 없다
     * @throws AnswerInProgressException 고른 답변을 아직 받는 중이다
     */
    fun save(
        actor: Actor,
        conversationId: UUID,
        pick: ResearchPick,
        request: IdempotentRequest,
        traceId: String,
        respond: (SavedResearch) -> StoredResponse,
    ): StoredResponse {
        val conversation = conversations.findByMember(conversationId, actor.userId) ?: throw ResourceNotFoundException()
        conversations.expireStale(conversationId)
        return transactions.execute {
            access.require(actor, conversation.channelId, ChannelAction.EDIT_CONTENT)
            requests.run(RequestScope(actor.userId, conversation.channelId), request) {
                respond(store(actor, conversation, pick, traceId))
            }
        }
    }

    private fun store(actor: Actor, conversation: Conversation, pick: ResearchPick, traceId: String): SavedResearch {
        val channelId = conversation.channelId
        val answer = conversations.finishedAnswer(conversation.id, pick.messageId)
        if (conversation.contentId != null && contents.get(actor, conversation.contentId).topicId != pick.topicId) {
            throw UnprocessableRequestException(mapOf("topicId" to "이 대화가 연결된 콘텐츠의 주제가 아닙니다"))
        }
        val draft = researchDraftIn(answer.text)
        val recorded = try {
            research.record(channelId, pick.topicId, draft, ReadScope(conversation.id, 1..answer.seq))
        } catch (rejected: UnprocessableRequestException) {
            // 주제의 잠금을 기다리는 사이 권한이 회수됐으면 주제의 상태도 알리지 않는다
            access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
            throw rejected
        }
        // 같은 키의 앞 요청이나 주제의 잠금을 기다리는 사이 권한이 회수됐으면 저장한 것까지 롤백한다
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        val claims = recorded.pack.claims
        val saved = SavedResearch(
            pick.topicId, recorded.pack.revision.researchRevision, claims.size, claims.sumOf { it.evidence.size },
            recorded.carriedEvidenceCount,
        )
        audit.record(
            AuditEvent(
                actor.userId, channelId, "RESEARCH_DRAFT_SAVED", "TOPIC", saved.topicId, traceId,
                mapOf(
                    "conversationId" to conversation.id.toString(),
                    "messageId" to answer.id.toString(),
                    "researchRevision" to saved.researchRevision.toString(),
                    "claimCount" to saved.claimCount.toString(),
                    "evidenceCount" to saved.evidenceCount.toString(),
                    "carriedEvidenceCount" to saved.carriedEvidenceCount.toString(),
                ),
            ),
        )
        return saved
    }
}
