package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.domain.model.ImportFormat
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.global.hash.sha256Hex
import foundry.support.StorageApiTest
import foundry.support.addChannel
import foundry.support.count
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** 서버가 만든 파일의 저장. 줄 음성으로 쓰는 전체 순서는 NarrationLineGeneratorTest 가 본다. */
@StorageApiTest
class GeneratedAssetsTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val transactions: TransactionTemplate,
    assets: AssetStore,
    storage: ObjectStorage,
) {
    private val files = GeneratedAssets(assets, storage)
    private val file = GeneratedFile(jdbc.addChannel(), UUID.randomUUID(), ImportFormat.WAV)

    /** 두 번째 내용을 기록하면 행의 해시가 실제 object 와 달라진다. */
    @Test
    fun `a file already in place wins over the new content`() {
        assertNull(files.find(file))
        files.put(file, "first".toByteArray())
        val stored = files.put(file, "second".toByteArray())
        assertArrayEquals("first".toByteArray(), stored.bytes)
        assertEquals(sha256Hex("first".toByteArray()), stored.sha256)
    }

    @Test
    fun `transfers stay out of a transaction and the row stays in the caller's`() {
        val stored = files.put(file, "first".toByteArray())
        assertThrows(IllegalStateException::class.java) { transactions.execute { files.find(file) } }
        assertThrows(IllegalStateException::class.java) { transactions.execute { files.put(file, stored.bytes) } }
        assertThrows(IllegalStateException::class.java) { record(stored) }
        transactions.executeWithoutResult {
            record(stored)
            it.setRollbackOnly()
        }
        assertEquals(0, jdbc.count("assets WHERE id = ?", file.assetId))
        transactions.executeWithoutResult { record(stored) }
        // 올린 임시 파일이 없으므로 정리 작업의 대상이 아니다
        assertEquals(1, jdbc.count("assets WHERE id = ? AND status = 'READY' AND temp_purged_at IS NOT NULL", file.assetId))
    }

    private fun record(stored: StoredFile) = files.record(stored, 1, SourceMode.MOCK, RightsStatus.NOT_PUBLISHABLE, "시험")
}
