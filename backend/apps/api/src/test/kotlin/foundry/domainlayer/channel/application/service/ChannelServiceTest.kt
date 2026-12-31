package foundry.domainlayer.channel.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.Channel
import foundry.domainlayer.channel.application.port.out.ChannelNameStore
import foundry.domainlayer.channel.application.port.out.ChannelStore
import foundry.domainlayer.channel.application.port.out.MemberChannel
import foundry.domainlayer.channel.application.port.out.NewChannel
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.idempotency.IdempotencyStore
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import foundry.support.FakeAuditStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** 이름 변경의 검사 순서와 쓰는 조건. 잠금과 저장은 [ChannelNamePostgresTest] 가 본다. */
class ChannelServiceTest {
    private val channel = channel("과학")
    private val actor = Actor(UUID.randomUUID(), "someone", admin = true)
    private val audit = FakeAuditStore()

    /** 채널 행을 잠그거나 쓴 순서. */
    private val calls = mutableListOf<String>()

    @Test
    fun `renaming writes the name and one audit record`() {
        assertEquals("오늘의 과학", rename("오늘의 과학").channel.name)
        assertEquals(listOf("lock", "rename"), calls)
        val event = audit.events.single()
        assertEquals(listOf(actor.userId, channel.id, channel.id), listOf(event.actorId, event.channelId, event.entityId))
        assertEquals(listOf("CHANNEL_RENAMED", "CHANNEL"), listOf(event.action, event.entityType))
        assertEquals(mapOf("from" to "과학", "to" to "오늘의 과학"), event.details)
    }

    @Test
    fun `current name is not written again`() {
        assertEquals(channel, rename("과학").channel)
        assertEquals(listOf("lock"), calls)
        assertEquals(0, audit.events.size)
    }

    @Test
    fun `permission is checked before the channel is locked`() {
        assertThrows(ResourceNotFoundException::class.java) { rename("새 이름", role = null) }
        (ChannelRole.entries - ChannelRole.OWNER).forEach {
            assertThrows(ActionNotAllowedException::class.java) { rename("새 이름", it) }
        }
        assertEquals(0, calls.size + audit.events.size)
    }

    private fun channel(name: String, id: UUID = UUID.randomUUID()) =
        Channel(id, "science", name, "ko-KR", "Asia/Seoul", Instant.EPOCH)

    private fun rename(name: String, role: ChannelRole? = ChannelRole.OWNER): MemberChannel {
        val channels = object : ChannelStore {
            override fun roleOf(channelId: UUID, userId: UUID) = role
            override fun insert(id: UUID, channel: NewChannel): Channel = error("쓰지 않는다")
            override fun addMember(channelId: UUID, userId: UUID, role: ChannelRole) = error("쓰지 않는다")
            override fun findByMember(userId: UUID, after: String?, limit: Int): List<MemberChannel> = error("쓰지 않는다")
        }
        return ChannelService(ChannelAccess(channels), channels, names, IdempotentRequests(requests), audit)
            .rename(actor, channel.id, name, "trace")
    }

    private val names = object : ChannelNameStore {
        override fun lock(channelId: UUID): Channel {
            calls += "lock"
            return channel
        }

        override fun rename(channelId: UUID, name: String): Channel {
            calls += "rename"
            return channel(name, channelId)
        }
    }

    private val requests = object : IdempotencyStore {
        override fun claim(id: UUID, scope: RequestScope, request: IdempotentRequest) = error("쓰지 않는다")
        override fun find(scope: RequestScope, request: IdempotentRequest) = error("쓰지 않는다")
        override fun saveResponse(id: UUID, response: StoredResponse) = error("쓰지 않는다")
    }
}
