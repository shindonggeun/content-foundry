package foundry.domainlayer.channel.application.port.out

import foundry.domainlayer.channel.domain.model.ChannelRole
import java.time.Instant
import java.util.UUID

class NewChannel(val slug: String, val locale: String, val zoneId: String)

class Channel(val id: UUID, val slug: String, val locale: String, val zoneId: String, val createdAt: Instant)

interface ChannelStore {
    /** 이미 쓰는 slug 면 null. */
    fun insert(id: UUID, channel: NewChannel): Channel?

    fun addMember(channelId: UUID, userId: UUID, role: ChannelRole)

    /** 채널이 없거나 멤버가 아니면 null. */
    fun roleOf(channelId: UUID, userId: UUID): ChannelRole?

    /** 멤버인 채널을 slug 순서로, [after] 다음부터 [limit] 개까지. */
    fun findByMember(userId: UUID, after: String?, limit: Int): List<Channel>
}
