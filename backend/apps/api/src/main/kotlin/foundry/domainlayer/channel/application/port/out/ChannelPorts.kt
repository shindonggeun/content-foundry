package foundry.domainlayer.channel.application.port.out

import foundry.domainlayer.channel.domain.model.ChannelRole
import java.time.Instant
import java.util.UUID

/** [slug] 는 주소에 쓰고 겹치지 않는다. [name] 은 화면에 보이고 겹쳐도 된다. 정하지 않으면 slug 를 쓴다. */
class NewChannel(val slug: String, name: String?, val locale: String, val zoneId: String) {
    val name: String = name ?: slug
}

class Channel(
    val id: UUID,
    val slug: String,
    val name: String,
    val locale: String,
    val zoneId: String,
    val createdAt: Instant,
    val archivedAt: Instant? = null,
)

/** 부른 사람이 멤버인 채널과 그 사람의 역할. */
class MemberChannel(val channel: Channel, val role: ChannelRole)

interface ChannelStore {
    /** 이미 쓰는 slug 면 null. */
    fun insert(id: UUID, channel: NewChannel): Channel?

    fun addMember(channelId: UUID, userId: UUID, role: ChannelRole)

    /** 채널이 없거나 멤버가 아니면 null. */
    fun roleOf(channelId: UUID, userId: UUID): ChannelRole?

    /** 멤버인 채널을 slug 순서로, [after] 다음부터 [limit] 개까지. */
    fun findByMember(userId: UUID, after: String?, limit: Int): List<MemberChannel>

    /** 보관 기능이 없는 저장소는 일반 채널만 제공한다. */
    fun findArchivedByMember(userId: UUID, after: String?, limit: Int): List<MemberChannel> = emptyList()
}

interface ChannelNameStore {
    /**
     * 같은 채널의 이름을 바꾸는 트랜잭션끼리 차례로 하게 행을 잠근다. 채널이 없으면 null.
     * 채널을 FK 로 가리키는 다른 테이블의 INSERT 는 막지 않는다.
     */
    fun lock(channelId: UUID): Channel?

    /** [lock] 한 채널의 이름을 바꾼다. */
    fun rename(channelId: UUID, name: String): Channel
}
