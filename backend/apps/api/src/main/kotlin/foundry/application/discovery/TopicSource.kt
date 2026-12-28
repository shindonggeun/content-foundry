package foundry.application.discovery

import java.net.URI
import java.net.URISyntaxException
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

private const val MAX_HOST_LENGTH = 253

/** DNS 이름만 받는다. 마지막 라벨이 글자로 시작해 숫자로 적은 IP 와 `localhost` 는 걸린다. */
private val HOST = Regex("""([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]""")

/**
 * 등록할 주소의 정규형. 피드로 받을 수 없는 모양이면 null.
 *
 * 등록할 때의 주소 검사는 여기에만 둔다. 이름이 내부 네트워크로 풀리는지는 바뀔 수 있어 접속하는 [FeedPort] 가 본다.
 */
internal fun feedUrl(raw: String): String? {
    // 한글 경로를 인코딩한다. 같은 주소가 두 모양으로 등록되지 않는다
    val uri = try {
        URI(URI(raw).toASCIIString())
    } catch (_: URISyntaxException) {
        return null
    }
    val host = uri.host?.lowercase() ?: return null
    if (uri.scheme?.lowercase() != "https" || host.length > MAX_HOST_LENGTH || !HOST.matches(host)) return null
    if (uri.rawUserInfo != null || uri.port != -1 && uri.port != 443) return null
    val url = "https://$host" + uri.rawPath.ifEmpty { "/" } + uri.rawQuery?.let { "?$it" }.orEmpty()
    return url.takeIf { it.length <= MAX_URL_LENGTH }
}
