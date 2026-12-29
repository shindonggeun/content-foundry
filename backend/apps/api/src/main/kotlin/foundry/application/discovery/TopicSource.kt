package foundry.application.discovery

import foundry.domainlayer.search.domain.model.WebUrl
import java.time.Instant
import java.util.UUID

/** 등록한 RSS·Atom 주소. [archivedAt] 이 있으면 더 읽지 않는다. */
class TopicSource(
    val id: UUID,
    val channelId: UUID,
    val name: String,
    val url: String,
    val archivedAt: Instant?,
    val createdAt: Instant,
)

interface TopicSourceStore {
    /** 채널의 활성 출처 수. 트랜잭션이 끝날 때까지 이 채널의 다른 등록이 기다리게 해, 센 수가 넣을 때까지 맞다. */
    fun lockAndCount(channelId: UUID): Int

    /** 활성 출처에 같은 [url] 이 있으면 쓰지 않고 null. */
    fun insert(id: UUID, channelId: UUID, name: String, url: String, createdBy: UUID): TopicSource?

    /** 등록한 순서. */
    fun findActive(channelId: UUID): List<TopicSource>

    /** 출처가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(sourceId: UUID, userId: UUID): TopicSource?

    /** 새로 보관했으면 그 출처, 이미 보관했으면 null. */
    fun archive(sourceId: UUID): TopicSource?
}

/**
 * 등록할 주소의 정규형. 피드로 받을 수 없는 모양이면 null.
 * 이름이 내부 네트워크로 풀리는지는 바뀔 수 있어 접속하는 [FeedPort] 가 본다.
 */
internal fun feedUrl(raw: String): String? = WebUrl.parse(raw)?.takeIf { it.secure }?.value
