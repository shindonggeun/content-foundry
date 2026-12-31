package foundry.domainlayer.speech.application.service

import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.PermanentJobException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import java.util.UUID

class NarrationLineHandlerTest {
    private val generator = mock(NarrationLineGenerator::class.java)
    private val handler = NarrationLineHandler(generator)
    private val lease = Lease()
    private val trackId = UUID.randomUUID()
    private val accountId = UUID.randomUUID()
    private val input = mapOf(
        "trackId" to "$trackId", "lineNo" to "2", "accountId" to "$accountId",
        "round" to "1", "scriptApprovalId" to "${UUID.randomUUID()}",
    )

    private fun job(input: Map<String, String>) = AcceptedJob(
        id = UUID.randomUUID(), channelId = UUID.randomUUID(), type = JobType.NARRATION_LINE, generation = 1, attempt = 1,
        maxAttempts = 3, leaseToken = UUID.randomUUID(), traceId = "trace", input = input, commandEventId = UUID.randomUUID(),
    )

    @Test
    fun `the line in the input is generated with this job and lease`() {
        val job = job(input)
        handler.run(job, lease)
        verify(generator).generate(job, lease, accountId, trackId, 2)
        verifyNoMoreInteractions(generator)
    }

    /** 다시 해도 같으므로 재시도하지 않는다. 빈칸은 키가 없는 것이다. */
    @ParameterizedTest
    @CsvSource(
        "trackId,", "trackId, line-1", "trackId, 1-1-1-1-1", "accountId,", "accountId, ''",
        "lineNo,", "lineNo, 0", "lineNo, -1", "lineNo, 1.5", "lineNo, 2147483648",
    )
    fun `an unreadable input stops before the generator`(name: String, value: String?) {
        val broken = if (value == null) input - name else input + (name to value)
        val failure = assertThrows(PermanentJobException::class.java) { handler.run(job(broken), lease) }
        assertEquals("NARRATION_INPUT_INVALID", failure.errorCode)
        verifyNoInteractions(generator)
    }
}
