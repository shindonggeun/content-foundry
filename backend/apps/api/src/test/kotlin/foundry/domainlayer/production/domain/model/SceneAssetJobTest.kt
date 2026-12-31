package foundry.domainlayer.production.domain.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.util.UUID

class SceneAssetJobTest {
    private fun id(n: Int) = UUID.fromString("00000000-0000-4000-8000-00000000000$n")
    private val job = SceneAssetJob(id(1), id(2), SceneStep.IMAGE, round = 1, accountId = id(3), sceneMs = 6_500)

    /** 값이 바뀌면 이미 만든 작업과 파일을 찾지 못해 다시 산다. */
    @Test
    fun `the job and its file keep their ids`() {
        assertEquals("c17c0369-e8af-351a-8bf6-9f712fe72ff7", "${job.id}")
        assertEquals("62951bb6-ac07-327f-ac2f-1fcc7a4e48f1", "${job.assetId}")
        assertEquals(job.copy(round = 2), job.next)
        assertEquals(job.assetId, job.next.copy(accountId = id(4), sceneMs = 1).assetId, "뒤 작업이 앞 작업의 파일을 찾는다")
        val others = listOf(job.next, job.copy(productionId = id(5)), job.copy(sceneId = id(5)), job.copy(step = SceneStep.VIDEO))
        assertEquals(5, (others + job).map { it.id }.toSet().size)
        assertEquals(4, (others + job).map { it.assetId }.toSet().size)
    }

    @Test
    fun `an input is read back only as it was written`() {
        assertEquals(job, SceneAssetJob.parse(job.toInput() + ("scriptApprovalId" to "${id(9)}")))
        job.toInput().keys.forEach { assertNull(SceneAssetJob.parse(job.toInput() - it), it) }
    }

    @ParameterizedTest
    @CsvSource("productionId, 1-1-1-1-1", "sceneId, x", "accountId, ''", "step, image", "step, AUDIO", "round, 0", "round, 01", "round, x", "sceneMs, 0", "sceneMs, 6500.0")
    fun `a value of another shape is refused`(name: String, value: String) =
        assertNull(SceneAssetJob.parse(job.toInput() + (name to value)))
}
