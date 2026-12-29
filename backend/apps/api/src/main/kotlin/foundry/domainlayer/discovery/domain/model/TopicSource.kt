package foundry.domainlayer.discovery.domain.model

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

/**
 * 등록할 주소의 정규형. 피드로 받을 수 없는 모양이면 null.
 * 이름이 내부 네트워크로 풀리는지는 바뀔 수 있어 접속하는 `FeedPort` 가 본다.
 */
internal fun feedUrl(raw: String): String? = WebUrl.parse(raw)?.takeIf { it.secure }?.value
