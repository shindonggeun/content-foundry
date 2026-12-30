package foundry.global.logging

import org.slf4j.MDC
import java.util.UUID

/** 모든 역할이 같은 이름으로 쓰는 로그의 MDC 키. 줄 앞에 찍는 모양은 `application.yml` 에 있다. */
internal object LogKeys {
    const val TRACE_ID = "traceId"
    const val JOB_ID = "jobId"
    const val CONTENT_ID = "contentId"
}

/**
 * [work] 동안의 로그에 ID 를 붙인다. null 인 ID 는 바깥 값을 그대로 둔다.
 *
 * 끝나면 바깥 값을 되돌린다. `MDC.putCloseable` 은 닫을 때 지우기만 해서, 겹쳐 쓰면 뒤 로그의 traceId 가 사라진다.
 */
internal inline fun <T> withLogContext(traceId: String?, jobId: UUID? = null, contentId: UUID? = null, work: () -> T): T {
    val before = putLogContext(
        mapOf(LogKeys.TRACE_ID to traceId, LogKeys.JOB_ID to jobId?.toString(), LogKeys.CONTENT_ID to contentId?.toString()),
    )
    try {
        return work()
    } finally {
        before.forEach { (key, value) -> if (value == null) MDC.remove(key) else MDC.put(key, value) }
    }
}

/** 바꾼 키의 이전 값을 돌려준다. */
internal fun putLogContext(ids: Map<String, String?>): Map<String, String?> =
    ids.filterValues { it != null }.mapValues { (key, value) -> MDC.get(key).also { MDC.put(key, value) } }
