package foundry.domainlayer.auth.application.service

import foundry.domainlayer.auth.application.port.out.ThrottleScope
import foundry.domainlayer.auth.application.port.out.ThrottleStore
import foundry.global.hash.stableHash
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/** 시도가 많아 잠시 막혔다. 계정이 있는지, 값이 맞는지는 알려 주지 않는다. */
class TooManyAttemptsException(val scope: ThrottleScope, val retryAfter: Duration) :
    RuntimeException("시도가 많아 잠시 막혔습니다")

/**
 * 로그인과 코드 확인의 시도 제한. 확인하기 전에 [reserve] 로 세고 성공하면 되돌린다.
 * 확인하는 도중 프로세스가 죽거나 요청이 동시에 와도 세지 않은 시도가 없다.
 */
class AttemptThrottle(private val store: ThrottleStore) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val lastPurge = AtomicLong(System.nanoTime() - PURGE_INTERVAL.toNanos())

    fun reserve(scope: ThrottleScope, key: String) {
        purgeSometimes()
        store.reserve(scope, keyHash(scope, key), DELAYS.getValue(scope))
            ?.let { throw TooManyAttemptsException(scope, it) }
    }

    fun reset(scope: ThrottleScope, key: String) = quietly { store.reset(scope, keyHash(scope, key)) }

    fun refund(scope: ThrottleScope, key: String) = quietly { store.refund(scope, keyHash(scope, key)) }

    private fun keyHash(scope: ThrottleScope, key: String) = stableHash("throttle-v1", scope.name, key)

    private fun purgeSometimes() {
        val last = lastPurge.get()
        val now = System.nanoTime()
        if (now - last >= PURGE_INTERVAL.toNanos() && lastPurge.compareAndSet(last, now)) quietly { store.purge() }
    }

    /** 이미 확인을 마친 요청을 실패로 바꾸지 않는다. 남은 횟수는 다음 성공이나 24시간 창이 지운다. */
    private fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            log.warn("시도 제한 기록을 정리하지 못했습니다", e)
        }
    }

    private companion object {
        val PURGE_INTERVAL: Duration = Duration.ofMinutes(10)
        const val MAX_DELAY = 900
        val DELAYS = mapOf(
            ThrottleScope.ACCOUNT to delays(free = 5),
            ThrottleScope.ADDRESS to delays(free = 20),
            ThrottleScope.MFA to delays(free = 5),
        )

        /** n번째 시도 뒤의 대기(초). [free] 번째부터 5초이고, 두 배씩 늘어 15분에서 멈춘다. */
        fun delays(free: Int): List<Int> =
            List(free - 1) { 0 } + generateSequence(5) { it * 2 }.takeWhile { it < MAX_DELAY } + MAX_DELAY
    }
}
