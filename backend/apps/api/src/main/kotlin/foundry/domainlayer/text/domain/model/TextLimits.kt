package foundry.domainlayer.text.domain.model

import java.time.Duration

enum class LimitKind(val defaultPause: Duration) {
    /** 구독에 포함된 사용량을 다 썼다. */
    USAGE_LIMIT(Duration.ofHours(1)),

    /** 짧은 시간에 많이 보냈다. */
    RATE_LIMIT(Duration.ofMinutes(1)),
}

/** 공급사가 한도에 닿았다고 답했다. [retryAfter] 는 공급사가 알려 준 값이고 없으면 null. */
class TextLimit(val kind: LimitKind, private val retryAfter: Duration? = null) {
    /** 새 요청을 멈출 기간. 0 이나 며칠처럼 믿기 어려운 값은 자른다. */
    val pause: Duration get() = (retryAfter ?: kind.defaultPause).coerceIn(MIN_PAUSE, MAX_PAUSE)

    private companion object {
        val MIN_PAUSE: Duration = Duration.ofMinutes(1)

        /** `text_provider_pauses_window` 와 같다. */
        val MAX_PAUSE: Duration = Duration.ofHours(24)
    }
}
