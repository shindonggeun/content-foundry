package foundry.domainlayer.topic.application.port.out

import foundry.domainlayer.topic.domain.model.NewTopic
import foundry.domainlayer.topic.domain.model.Topic
import foundry.domainlayer.topic.domain.model.TopicStatus
import java.util.UUID

interface TopicStore {
    fun insert(id: UUID, channelId: UUID, topic: NewTopic, status: TopicStatus): Topic

    /** 주제가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(topicId: UUID, userId: UUID): Topic?

    /** 트랜잭션이 끝날 때까지 주제를 잠그고 읽는다. 이 채널의 주제가 아니면 null. */
    fun lock(channelId: UUID, topicId: UUID): Topic?

    /** 주제를 반려한다. 콘텐츠가 있으면 바꾸지 않고 false. 그 사이 콘텐츠가 생기지 않게 주제부터 잠근다. */
    fun rejectUnused(topicId: UUID): Boolean
}
