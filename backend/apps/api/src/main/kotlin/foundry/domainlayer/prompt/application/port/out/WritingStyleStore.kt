package foundry.domainlayer.prompt.application.port.out

import foundry.domainlayer.prompt.domain.model.WritingStyle
import foundry.domainlayer.prompt.domain.model.WritingStyleValues
import java.util.UUID

/** 버전은 지우거나 바꾸지 않는다. */
interface WritingStyleStore {
    /** 가장 큰 버전. 저장한 적이 없으면 null. */
    fun findCurrent(channelId: UUID): WritingStyle?

    /** [version] 이 이미 있으면 쓰지 않고 null. */
    fun insert(channelId: UUID, version: Int, values: WritingStyleValues, actorId: UUID): WritingStyle?
}
