package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.port.out.ContentHistoryEvent
import foundry.domainlayer.content.application.port.out.ContentHistoryStore
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.domain.model.ContentPosition
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import java.util.UUID

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class ContentHistoryPage(val items: List<ContentHistoryEvent>, val next: ContentPosition?)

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
