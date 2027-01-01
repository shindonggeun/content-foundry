package foundry.domainlayer.asset.domain.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class AssetRightsTest {
    /** 파일에는 기한이 없는 CLEARED 만 CLEARED 로 적는다. */
    @Test
    fun `status follows the expiry and the file status follows having one`() {
        fun both(rights: AssetRights) = rights.status to rights.fileStatus
        assertEquals(RightsStatus.CLEARED to RightsStatus.CLEARED, both(record()))
        assertEquals(RightsStatus.CLEARED to RightsStatus.REVIEW_REQUIRED, both(record(expiresAt = END)))
        assertEquals(RightsStatus.REVIEW_REQUIRED to RightsStatus.REVIEW_REQUIRED, both(record(expiresAt = END, expired = true)))
        val withdrawn = record(AssetRightsDecision.NOT_PUBLISHABLE)
        assertEquals(RightsStatus.NOT_PUBLISHABLE to RightsStatus.NOT_PUBLISHABLE, both(withdrawn))
    }

    @Test
    fun `report keeps the order asked and drops repeats`() {
        val files = List(5) { UUID.randomUUID() }
        val (first, second, withdrawn, expired, unknown) = files
        val latest = mapOf(
            first to record(credit = "가"), second to record(credit = "가"),
            withdrawn to record(AssetRightsDecision.NOT_PUBLISHABLE), expired to record(expiresAt = END, expired = true),
        )
        val clean = checkAssetRights(listOf(second, first, second), latest)
        assertEquals(emptyList<AssetRightsBlocker>(), clean.blockers)
        assertEquals(listOf(second, first).map { latest.getValue(it).id }, clean.rightsRecordIds)
        assertEquals(listOf("가"), clean.attributions)

        val blocked = checkAssetRights(listOf(unknown, expired, first, withdrawn, unknown), latest).blockers
        assertEquals(
            listOf(
                Triple(unknown, AssetRightsBlockReason.UNCONFIRMED, null),
                Triple(expired, AssetRightsBlockReason.EXPIRED, END),
                Triple(withdrawn, AssetRightsBlockReason.NOT_PUBLISHABLE, null),
            ),
            blocked.map { Triple(it.assetId, it.reason, it.expiredAt) },
        )
    }

    private fun record(
        decision: AssetRightsDecision = AssetRightsDecision.CLEARED,
        expiresAt: Instant? = null,
        expired: Boolean = false,
        credit: String? = null,
    ) = AssetRights(
        id = UUID.randomUUID(), seq = 1, decision = decision, toolName = null, licenseName = null, source = null,
        attributionText = credit, evidenceAssetId = null, expiresAt = expiresAt, note = null, confirmedBy = UUID.randomUUID(),
        confirmedAt = Instant.EPOCH, expired = expired,
    )

    private companion object {
        val END: Instant = Instant.parse("2126-01-01T00:00:00Z")
    }
}
