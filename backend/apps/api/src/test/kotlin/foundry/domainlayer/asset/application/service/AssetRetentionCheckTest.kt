package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetReference
import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.asset.application.port.out.AssetReferenceReader
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.support.channelAccess
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class AssetRetentionCheckTest {
    private val actor = Actor(UUID.randomUUID(), "fixture", admin = true)
    private val channel = UUID.randomUUID()
    private val asset = UUID.randomUUID()

    @Test
    fun `nonmembers and viewers cannot probe even as system admin`() {
        val reader = AssetReferenceReader { _, _ -> error("권한 확인 전에 조회했습니다") }
        assertThrows(ResourceNotFoundException::class.java) {
            AssetRetentionCheck(channelAccess(null), reader).inspect(actor, channel, asset)
        }
        assertThrows(ActionNotAllowedException::class.java) {
            AssetRetentionCheck(channelAccess(ChannelRole.VIEWER), reader).inspect(actor, channel, asset)
        }
    }

    @Test
    fun `disappeared target is distinct from empty and failed lookups`() {
        val files = mutableMapOf((channel to asset) to emptyList<AssetReference>())
        val access = channelAccess(ChannelRole.EDITOR)
        val check = AssetRetentionCheck(access) { ch, id -> files[ch to id] }
        val report = check.inspect(actor, channel, asset)
        assertEquals(RetentionStatus.UNVERIFIED, report.status)
        assertEquals(
            setOf(UnverifiedReference.CLAIM_EVIDENCE, UnverifiedReference.RENDER,
                UnverifiedReference.FINAL_APPROVAL, UnverifiedReference.PUBLICATION),
            report.unverified,
        )
        files.clear()
        assertThrows(ResourceNotFoundException::class.java) { check.inspect(actor, channel, asset) }
        val unavailable = AssetRetentionCheck(access) { _, _ -> error("조회 중단") }
        assertThrows(IllegalStateException::class.java) { unavailable.inspect(actor, channel, asset) }
    }

    @Test
    fun `same kind and id collapse without dropping other uses or implying complete coverage`() {
        val id = UUID.randomUUID()
        val scene = AssetReference(AssetReferenceKind.SCENE_VIDEO, id)
        val approval = AssetReference(AssetReferenceKind.SCRIPT_APPROVAL_CONTEXT, id)
        val published = AssetReference(AssetReferenceKind.PUBLISHED_CONTENT_CONTEXT, UUID.randomUUID())
        val uses = listOf(scene, scene, approval, published, published)
        val check = AssetRetentionCheck(channelAccess(ChannelRole.REVIEWER)) { _, _ -> uses }
        val report = check.inspect(actor, channel, asset)
        assertEquals(RetentionStatus.REFERENCED, report.status)
        assertEquals(setOf(scene, approval, published), report.references)
        assertEquals(UnverifiedReference.entries.toSet(), report.unverified)
    }
}
