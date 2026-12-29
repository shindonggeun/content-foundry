package foundry.application.content

import foundry.domainlayer.auth.domain.model.Actor
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/** 콘텐츠의 감사 기록 하나. 내용과 행위자는 담지 않는다. [revisionNo] 는 revision 의 기록이 아니면 null 이다. */
class ContentHistoryEvent(
    val id: UUID,
    val occurredAt: Instant,
    val type: String,
    val traceId: String,
    val revisionNo: Int?,
)

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class ContentHistoryPage(val items: List<ContentHistoryEvent>, val next: ContentPosition?)

interface ContentHistoryStore {
    /**
     * 콘텐츠와 그 revision 의 기록을 오래된 것부터, [after] 다음부터 [limit] 개까지. [after] 가 null 이면 처음부터다.
     * [channelId] 의 기록만 읽는다.
     */
    fun find(channelId: UUID, contentId: UUID, after: ContentPosition?, limit: Int): List<ContentHistoryEvent>
}

@Service
class ContentHistoryService(private val contents: ContentStore, private val history: ContentHistoryStore) {
    /** @throws ResourceNotFoundException 콘텐츠가 없거나 채널의 멤버가 아니다 */
    fun list(actor: Actor, contentId: UUID, after: ContentPosition?, limit: Int): ContentHistoryPage {
        val content = contents.findByMember(contentId, actor.userId) ?: throw ResourceNotFoundException()
        val found = history.find(content.channelId, content.id, after, limit + 1)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return ContentHistoryPage(items, last?.let { ContentPosition(it.occurredAt, it.id) })
    }
}
