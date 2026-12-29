package foundry.domainlayer.channel.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.support.channelAccess
import foundry.support.defaultSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** 검사 순서와 쓰는 조건. 트랜잭션과 동시 저장은 [ProductionSettingsPostgresTest] 가 본다. */
class ProductionSettingsServiceTest {
    private val channel = UUID.randomUUID()
    private val actor = Actor(UUID.randomUUID(), "someone", admin = false)
    private val rows = mutableListOf(row(1, defaultSettings))
    private val audited = mutableListOf<AuditEvent>()
    private val changed = defaultSettings.copy(voiceId = "fake-ko")

    /** true 면 읽은 뒤 다른 요청이 먼저 저장한 것처럼 답한다. */
    private var beaten = false

    @Test
    fun `saving adds the next version and one audit record`() {
        val saved = save(1, changed)
        assertEquals(2 to changed, saved.version to saved.values)
        assertEquals(listOf(1 to defaultSettings, 2 to changed), rows.map { it.version to it.values })
        val event = audited.single()
        assertEquals(listOf(actor.userId, channel, channel), listOf(event.actorId, event.channelId, event.entityId))
        assertEquals("PRODUCTION_SETTINGS_CHANGED", event.action)
    }

    @Test
    fun `stale version and lost race are conflicts`() {
        assertThrows(VersionConflictException::class.java) { save(2, changed) }
        beaten = true
        assertThrows(VersionConflictException::class.java) { save(1, changed) }
        assertNothingWritten()
    }

    @Test
    fun `unchanged values are not written but a stale version still conflicts`() {
        assertEquals(1, save(1, defaultSettings).version)
        assertThrows(VersionConflictException::class.java) { save(2, defaultSettings) }
        assertNothingWritten()
    }

    @Test
    fun `permission comes before the values and the values before the version`() {
        val unknown = defaultSettings.copy(voiceId = "unknown")
        assertThrows(ResourceNotFoundException::class.java) { save(2, unknown, role = null) }
        assertThrows(ResourceNotFoundException::class.java) { service(role = null).get(actor, channel) }
        assertThrows(ActionNotAllowedException::class.java) { save(2, unknown, ChannelRole.REVIEWER) }
        assertThrows(UnprocessableRequestException::class.java) { save(2, unknown) }
        assertNothingWritten()
        assertEquals(1, service(ChannelRole.VIEWER).get(actor, channel).version)
    }

    private fun save(version: Int, values: ProductionSettingsValues, role: ChannelRole? = ChannelRole.OWNER) =
        service(role).save(actor, channel, version, values, "trace")

    private fun assertNothingWritten() = assertEquals(1 to 0, rows.size to audited.size)

    private fun row(version: Int, values: ProductionSettingsValues) =
        ProductionSettings(channel, version, values, "Asia/Seoul", usingDefaults = version == 1, Instant.EPOCH)

    private fun service(role: ChannelRole?) = ProductionSettingsService(
        channelAccess(role),
        object : ProductionSettingsStore {
            override fun findCurrent(channelId: UUID) = rows.last()
            override fun find(channelId: UUID, version: Int) = rows.find { it.version == version }
            override fun findWithDiscoveryTime() = error("이 테스트는 쓰지 않는다")
            override fun insert(channelId: UUID, version: Int, values: ProductionSettingsValues, actorId: UUID) =
                !beaten && rows.add(row(version, values))
        },
        object : AuditStore {
            override fun record(event: AuditEvent) {
                audited += event
            }
        },
    )
}
