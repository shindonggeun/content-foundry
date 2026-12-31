package foundry.domainlayer.topic.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.domainlayer.topic.domain.model.Topic
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import java.util.UUID

/** 다른 도메인이 주제를 읽는 곳. */
@Service
class TopicReader(private val topics: TopicStore) {
    /** @throws ResourceNotFoundException 주제가 없거나 채널의 멤버가 아니다 */
    fun get(actor: Actor, topicId: UUID): Topic =
        topics.findByMember(topicId, actor.userId) ?: throw ResourceNotFoundException()
}
