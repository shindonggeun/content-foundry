package foundry.domainlayer.channel.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.support.channelAccess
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
        "VIEWER, MANAGE_SETTINGS, false",
        "EDITOR, MANAGE_SETTINGS, false",
        "REVIEWER, MANAGE_SETTINGS, false",
        "OWNER, MANAGE_SETTINGS, true",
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
        "VIEWER, CONFIRM_RIGHTS, false",
        "EDITOR, CONFIRM_RIGHTS, false",
        "REVIEWER, CONFIRM_RIGHTS, true",
        "OWNER, CONFIRM_RIGHTS, true",
        "VIEWER, APPROVE_EVIDENCE, false",
        "EDITOR, APPROVE_EVIDENCE, false",
        "REVIEWER, APPROVE_EVIDENCE, true",
        "OWNER, APPROVE_EVIDENCE, true",
        "VIEWER, APPROVE_SCRIPT, false",
        "EDITOR, APPROVE_SCRIPT, false",
        "REVIEWER, APPROVE_SCRIPT, true",
        "OWNER, APPROVE_SCRIPT, true",
    )
    fun `role decides the action`(role: ChannelRole, action: ChannelAction, allowed: Boolean) {
        val result = runCatching { channelAccess(role).require(actor(), channelId, action) }
        assertEquals(if (allowed) null else ActionNotAllowedException::class, result.exceptionOrNull()?.let { it::class })
        assertEquals(allowed, channelAccess(role).allows(UUID.randomUUID(), channelId, action))
    }

    @Test
    fun `non member and missing channel look the same even to an admin`() {
        val failures = listOf(channelId to actor(admin = true), UUID.randomUUID() to actor()).map { (id, actor) ->
            runCatching { channelAccess(role = null).require(actor, id, ChannelAction.VIEW) }.exceptionOrNull()
        }
        failures.forEach { assertEquals(ResourceNotFoundException::class, it?.let { e -> e::class }) }
        assertEquals(1, failures.map { it?.message }.toSet().size)
        assertEquals(false, channelAccess(role = null).allows(UUID.randomUUID(), channelId, ChannelAction.VIEW))
    }

    private fun actor(admin: Boolean = false) = Actor(UUID.randomUUID(), "someone", admin)
}
