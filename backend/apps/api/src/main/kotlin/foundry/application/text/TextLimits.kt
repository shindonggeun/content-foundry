package foundry.application.text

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

/** 공급사별로 새 요청을 멈춘 기간. 서버를 여러 개 띄워도 함께 지킨다. */
interface TextLimitStore {
    /** 멈춘 동안 남은 시간. 멈추지 않았으면 null. */
    fun remainingPause(provider: TextProvider): Duration?

    /** [duration] 동안 멈춘다. 더 늦은 시각까지 이미 멈췄으면 그대로 둔다. 롤백에 묻히지 않게 트랜잭션 밖에서 부른다. */
    fun pause(provider: TextProvider, kind: LimitKind, duration: Duration)
}
