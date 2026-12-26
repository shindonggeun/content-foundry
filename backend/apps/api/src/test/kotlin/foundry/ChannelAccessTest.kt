package foundry

import foundry.application.ActionNotAllowedException
import foundry.application.ResourceNotFoundException
import foundry.application.auth.Actor
import foundry.application.channel.Channel
import foundry.application.channel.ChannelAccess
import foundry.application.channel.ChannelAction
import foundry.application.channel.ChannelRole
import foundry.application.channel.ChannelStore
import foundry.application.channel.NewChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.util.UUID

/** `docs/contracts.md` 의 역할 표와 같아야 한다. */
class ChannelAccessTest {
    private val channelId = UUID.randomUUID()

    @ParameterizedTest
    @CsvSource(
        "VIEWER, VIEW, true",
        "EDITOR, VIEW, true",
        "REVIEWER, VIEW, true",
        "OWNER, VIEW, true",
        "VIEWER, START_JOB, false",
        "EDITOR, START_JOB, true",
        "REVIEWER, START_JOB, true",
        "OWNER, START_JOB, true",
        "VIEWER, IMPORT_ASSET, false",
        "EDITOR, IMPORT_ASSET, true",
        "REVIEWER, IMPORT_ASSET, true",
        "OWNER, IMPORT_ASSET, true",
        "VIEWER, EDIT_CONTENT, false",
        "EDITOR, EDIT_CONTENT, true",
        "REVIEWER, EDIT_CONTENT, true",
        "OWNER, EDIT_CONTENT, true",
    )
    fun `role decides the action`(role: ChannelRole, action: ChannelAction, allowed: Boolean) {
        val result = runCatching { access(role).require(actor(), channelId, action) }
        assertEquals(if (allowed) null else ActionNotAllowedException::class, result.exceptionOrNull()?.let { it::class })
    }

    @Test
    fun `non member and missing channel look the same even to an admin`() {
        val failures = listOf(channelId to actor(admin = true), UUID.randomUUID() to actor()).map { (id, actor) ->
            runCatching { access(role = null).require(actor, id, ChannelAction.VIEW) }.exceptionOrNull()
        }
        failures.forEach { assertEquals(ResourceNotFoundException::class, it?.let { e -> e::class }) }
        assertEquals(1, failures.map { it?.message }.toSet().size)
    }

    private fun actor(admin: Boolean = false) = Actor(UUID.randomUUID(), "someone", admin)

    private fun access(role: ChannelRole?) = ChannelAccess(
        object : ChannelStore {
            override fun roleOf(channelId: UUID, userId: UUID) = role
            override fun insert(id: UUID, channel: NewChannel): Channel = error("쓰지 않는다")
            override fun addMember(channelId: UUID, userId: UUID, role: ChannelRole) = error("쓰지 않는다")
            override fun findByMember(userId: UUID, after: String?, limit: Int): List<Channel> = error("쓰지 않는다")
        },
    )
}
