package foundry.domainlayer.job.domain.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration

/** handler 가 던진 예외를 다음 상태로 바꾸는 규칙. */
class JobFailureTest {
    /** 접수되지 않은 것이 확실하면 외부 효과가 있는 종류도 다시 실행한다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `classified failures do not depend on the job type`(externalEffect: Boolean) {
        assertEquals(
            AttemptEnd(JobStatus.RETRY_WAIT, AttemptOutcome.RETRYABLE_ERROR, "PROVIDER_BUSY", Duration.ofSeconds(10)),
            attemptEnd(RetryableJobException("PROVIDER_BUSY"), externalEffect, attempt = 1, maxAttempts = 3),
        )
        assertEquals(
            AttemptEnd(JobStatus.FAILED, AttemptOutcome.PERMANENT_ERROR, "INPUT_REJECTED"),
            attemptEnd(PermanentJobException("INPUT_REJECTED"), externalEffect, attempt = 1, maxAttempts = 3),
        )
    }

    /** Error 도 예외와 같다. */
    @Test
    fun `an unclassified failure is repeated only without external effects`() {
        listOf(IllegalStateException(), NotImplementedError(), InterruptedException()).forEach {
            assertEquals(
                AttemptEnd(JobStatus.RETRY_WAIT, AttemptOutcome.RETRYABLE_ERROR, "UNCLASSIFIED_ERROR", Duration.ofSeconds(10)),
                attemptEnd(it, externalEffect = false, attempt = 1, maxAttempts = 3),
            )
            assertEquals(
                AttemptEnd(JobStatus.NEEDS_RECONCILIATION, AttemptOutcome.OUTCOME_UNKNOWN, "UNCLASSIFIED_ERROR"),
                attemptEnd(it, externalEffect = true, attempt = 1, maxAttempts = 3),
            )
        }
    }

    /** 결과를 모르는 실행은 시도를 다 썼어도 실패로 닫지 않는다. */
    @ParameterizedTest
    @CsvSource("2, RETRY_WAIT", "3, FAILED")
    fun `the last attempt ends the job unless its outcome is unknown`(attempt: Int, expected: JobStatus) {
        val ends = listOf(RetryableJobException("PROVIDER_BUSY") to true, IllegalStateException() to false)
            .map { (failure, externalEffect) -> attemptEnd(failure, externalEffect, attempt, maxAttempts = 3) }
        assertEquals(List(2) { expected to AttemptOutcome.RETRYABLE_ERROR }, ends.map { it.status to it.outcome })
        val unknown = attemptEnd(IllegalStateException(), externalEffect = true, attempt, maxAttempts = 3)
        assertEquals(JobStatus.NEEDS_RECONCILIATION, unknown.status)
    }

    /** 끝없이 긴 값이 실패 기록을 예외로 만들면 접수되지 않은 요청이 결과 불명으로 남는다. */
    @ParameterizedTest
    @CsvSource(
        "1,, 10", "2,, 30", "3,, 120", "9,, 120", "1, 9, 10", "1, 11, 11", "2, 11, 30", "1, -5, 10",
        "1, 86399, 86399", "1, 86401, 86400", "1, ${Long.MAX_VALUE}, 86400",
    )
    fun `the wait grows with attempts and never undercuts the provider`(attempt: Int, retryAfter: Long?, seconds: Long) {
        val failure = RetryableJobException("PROVIDER_BUSY", retryAfter?.let(Duration::ofSeconds))
        assertEquals(Duration.ofSeconds(seconds), attemptEnd(failure, externalEffect = true, attempt, maxAttempts = 10).retryDelay)
    }

    /** 화면은 앞에서부터 읽는다. 렌더는 같은 장면의 같은 이유를 자막마다 준다. */
    @Test
    fun `problems are kept once each in scene order up to the limit`() {
        fun kept(vararg problems: JobProblem) =
            attemptEnd(PermanentJobException("INPUT_REJECTED", problems = problems.toList()), externalEffect = false, attempt = 1, maxAttempts = 3).problems
        val (whole, second, later) = listOf(JobProblem("B_CODE"), JobProblem("A_CODE", 2), JobProblem("B_CODE", 2))
        val last = JobProblem("A_CODE", 10)
        assertEquals(listOf(whole, second, later, last), kept(last, later, second, whole, later, whole))
        val many = List(201) { JobProblem("A_CODE", it + 1) }
        assertEquals(many.take(200), kept(*many.reversed().toTypedArray()))
        assertEquals(emptyList<JobProblem>(), kept())
    }

    @Test
    fun `a problem holds a code and a scene number only`() {
        listOf<() -> Any>({ JobProblem("장면이 무음입니다", 1) }, { JobProblem("A".repeat(65)) }, { JobProblem("SCENE_VOICE_MISSING", 0) })
            .forEach { assertThrows(IllegalArgumentException::class.java) { it() } }
    }

    /** `last_error_code` 는 64자다. 넘치면 실패를 적지 못한다. */
    @Test
    fun `an error code outside the format is rejected without repeating it`() {
        listOf("", "A", "provider_busy", "PROVIDER BUSY", "A".repeat(65)).forEach { code ->
            listOf({ RetryableJobException(code) }, { PermanentJobException(code) }).forEach { create ->
                val rejected = assertThrows(IllegalArgumentException::class.java) { create() }
                assertEquals("errorCode 의 형식이 올바르지 않습니다", rejected.message)
            }
        }
        RetryableJobException("A".repeat(64))
    }
}
