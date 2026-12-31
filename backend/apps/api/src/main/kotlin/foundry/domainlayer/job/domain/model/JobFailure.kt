package foundry.domainlayer.job.domain.model

import java.time.Duration

private val ERROR_CODE = Regex("[A-Z][A-Z0-9_]{1,63}")
private const val UNCLASSIFIED_ERROR = "UNCLASSIFIED_ERROR"

/** 장면 60개에서 배치가 한 번에 찾을 수 있는 이유(장면마다 셋과 전체 셋)가 모두 들어간다. V45 의 CHECK 와 같다. */
internal const val MAX_JOB_PROBLEMS = 200

/** 더 긴 대기는 사람이 볼 일이다. 이만큼씩 기다리다 시도를 다 쓰면 FAILED 가 된다. */
private val MAX_RETRY_AFTER = Duration.ofHours(24)

/**
 * 외부에 아무 효과도 남기지 않은 것이 확실한 일시 오류. 시도가 남아 있으면 다시 실행한다.
 *
 * @param errorCode `jobs.last_error_code`. 화면에 보이므로 받은 값을 넣지 않는다
 * @param retryAfter 공급사가 알려 준 대기 시간. 기본 간격보다 길 때만 쓰고, 24시간이 넘으면 24시간으로 본다
 * @param onRetry RETRY_WAIT 를 적는 트랜잭션에서 함께 할 쓰기. 던지면 둘 다 되돌아간다. 시도를 다 쓰면 부르지 않는다.
 *   작업 행을 잠근 채 부르므로 콘텐츠나 주제를 잠그지 않는다. 접수는 반대 순서로 잠가 교착한다
 */
class RetryableJobException(
    val errorCode: String, val retryAfter: Duration? = null, cause: Throwable? = null, val onRetry: (() -> Unit)? = null,
) : RuntimeException(errorCode, cause) {
    init {
        require(ERROR_CODE.matches(errorCode)) { "errorCode 의 형식이 올바르지 않습니다" }
    }
}

/**
 * 실패한 이유 하나와 고칠 곳. 화면에 보이므로 코드와 번호만 둔다.
 *
 * @param code 뜻은 작업 종류가 정한다. 형식은 `errorCode` 와 같다
 * @param sceneNo 1부터 센 장면 번호. 작업 전체의 문제거나 장면을 모르면 null
 */
data class JobProblem(val code: String, val sceneNo: Int? = null) {
    init {
        require(ERROR_CODE.matches(code)) { "code 의 형식이 올바르지 않습니다" }
        require(sceneNo == null || sceneNo >= 1) { "장면 번호는 1부터 시작합니다" }
    }
}

/**
 * 다시 실행해도 같은 실패. 외부에 요청을 보냈으면 그 결과가 확정됐을 때만 던진다. 모르는데 던지면 대조할 기회가 없다.
 * [errorCode] 는 [RetryableJobException] 과 같다.
 *
 * @param problems [errorCode] 만으로는 고칠 곳을 모를 때 준다. 시도에 함께 적는다
 */
class PermanentJobException(
    val errorCode: String, cause: Throwable? = null, val problems: List<JobProblem> = emptyList(),
) : RuntimeException(errorCode, cause) {
    init {
        require(ERROR_CODE.matches(errorCode)) { "errorCode 의 형식이 올바르지 않습니다" }
    }
}

/** 시도 하나가 끝난 뒤의 작업 상태와 `job_attempts` 에 남길 값. [retryDelay] 는 RETRY_WAIT 일 때만 쓴다. */
data class AttemptEnd(
    val status: JobStatus,
    val outcome: AttemptOutcome,
    val errorCode: String? = null,
    val retryDelay: Duration = Duration.ZERO,
    val problems: List<JobProblem> = emptyList(),
) {
    companion object {
        val SUCCEEDED = AttemptEnd(JobStatus.SUCCEEDED, AttemptOutcome.SUCCEEDED)
    }
}

/** 분류하지 않은 예외는 결과를 모르는 것이다. 외부 효과가 있을 수 있으면 사람이 대조할 때까지 다시 실행하지 않는다. */
internal fun attemptEnd(failure: Throwable, externalEffect: Boolean, attempt: Int, maxAttempts: Int): AttemptEnd {
    fun retry(errorCode: String, retryAfter: Duration = Duration.ZERO) =
        if (attempt >= maxAttempts) AttemptEnd(JobStatus.FAILED, AttemptOutcome.RETRYABLE_ERROR, errorCode)
        else AttemptEnd(JobStatus.RETRY_WAIT, AttemptOutcome.RETRYABLE_ERROR, errorCode, maxOf(backoff(attempt), retryAfter))

    return when {
        failure is RetryableJobException ->
            retry(failure.errorCode, minOf(failure.retryAfter ?: Duration.ZERO, MAX_RETRY_AFTER))
        failure is PermanentJobException ->
            AttemptEnd(JobStatus.FAILED, AttemptOutcome.PERMANENT_ERROR, failure.errorCode, problems = recorded(failure.problems))
        externalEffect -> AttemptEnd(JobStatus.NEEDS_RECONCILIATION, AttemptOutcome.OUTCOME_UNKNOWN, UNCLASSIFIED_ERROR)
        else -> retry(UNCLASSIFIED_ERROR)
    }
}

/** 같은 장면의 같은 이유는 한 번만, 전체의 문제부터 장면 순서로 적는다. 한도를 넘으면 앞의 것만 남긴다. */
private fun recorded(problems: List<JobProblem>): List<JobProblem> =
    problems.distinct().sortedWith(compareBy({ it.sceneNo ?: 0 }, { it.code })).take(MAX_JOB_PROBLEMS)

/** [attempt] 번째 시도가 실패한 뒤 기다리는 시간. */
private fun backoff(attempt: Int): Duration = when (attempt) {
    1 -> Duration.ofSeconds(10)
    2 -> Duration.ofSeconds(30)
    else -> Duration.ofMinutes(2)
}
