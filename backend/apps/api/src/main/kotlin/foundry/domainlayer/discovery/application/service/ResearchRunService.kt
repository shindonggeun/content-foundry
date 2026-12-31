package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.discovery.application.port.out.ResearchRunStore
import foundry.domainlayer.discovery.domain.model.ResearchRun
import foundry.domainlayer.discovery.domain.model.ResearchRunPosition
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import java.util.UUID

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class ResearchRunPage(val items: List<ResearchRun>, val next: ResearchRunPosition?)

/** 접수는 [ResearchJobs] 가 맡는다. */
@Service
class ResearchRunService(private val topics: TopicReader, private val runs: ResearchRunStore) {
    /** @throws ResourceNotFoundException 주제가 없거나 채널의 멤버가 아니다 */
    fun list(actor: Actor, topicId: UUID, after: ResearchRunPosition?, limit: Int): ResearchRunPage {
        val found = runs.findByTopic(topics.get(actor, topicId).channelId, topicId, after, limit + 1)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return ResearchRunPage(items, last?.let { ResearchRunPosition(it.createdAt, it.id) })
    }
}
