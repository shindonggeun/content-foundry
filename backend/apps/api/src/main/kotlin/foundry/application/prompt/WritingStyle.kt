package foundry.application.prompt

import java.time.Instant
import java.util.UUID

/** 운영자가 정하는 말투. 템플릿의 채널 변수로만 쓴다. */
data class WritingStyleValues(val tone: String, val audience: String, val avoid: List<String>)

class WritingStyle(val channelId: UUID, val version: Int, val values: WritingStyleValues, val updatedAt: Instant)

/** 버전은 지우거나 바꾸지 않는다. */
interface WritingStyleStore {
    /** 가장 큰 버전. 저장한 적이 없으면 null. */
    fun findCurrent(channelId: UUID): WritingStyle?

    /** [version] 이 이미 있으면 쓰지 않고 null. */
    fun insert(channelId: UUID, version: Int, values: WritingStyleValues, actorId: UUID): WritingStyle?
}
