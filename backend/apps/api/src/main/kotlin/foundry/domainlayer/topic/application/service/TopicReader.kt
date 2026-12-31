package foundry.domainlayer.topic.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.domainlayer.topic.domain.model.Topic
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 다른 도메인이 주제를 읽는 곳. */
@Service
class TopicReader(private val topics: TopicStore) {
    /** @throws ResourceNotFoundException 주제가 없거나 채널의 멤버가 아니다 */
    fun get(actor: Actor, topicId: UUID): Topic =
        topics.findByMember(topicId, actor.userId) ?: throw ResourceNotFoundException()

    /** 부르는 쪽의 트랜잭션이 끝날 때까지 주제를 잠그고 읽는다. 이 채널의 주제가 아니면 null. 권한은 부르는 쪽이 확인한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lock(channelId: UUID, topicId: UUID): Topic? = topics.lock(channelId, topicId)
}
