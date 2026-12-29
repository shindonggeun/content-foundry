package foundry.domainlayer.content.application.port.out

import foundry.domainlayer.content.domain.model.ContentPosition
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

interface ContentHistoryStore {
    /**
     * 콘텐츠와 그 revision 의 기록을 오래된 것부터, [after] 다음부터 [limit] 개까지. [after] 가 null 이면 처음부터다.
     * [channelId] 의 기록만 읽는다.
     */
    fun find(channelId: UUID, contentId: UUID, after: ContentPosition?, limit: Int): List<ContentHistoryEvent>
}
