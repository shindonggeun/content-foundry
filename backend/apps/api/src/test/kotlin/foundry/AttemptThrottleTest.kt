package foundry

import foundry.application.auth.AttemptThrottle
import foundry.application.auth.ThrottleScope
import foundry.application.auth.ThrottleStore
import foundry.application.auth.TooManyAttemptsException
import foundry.support.FakeAuthStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Duration

class AttemptThrottleTest {
    private val store = FakeAuthStore()
    private val throttle = AttemptThrottle(store)

    @ParameterizedTest
    @CsvSource("ACCOUNT, 4", "ADDRESS, 19", "MFA, 4")
    fun `the wait doubles up to fifteen minutes`(scope: ThrottleScope, free: Int) {
        repeat(free) { throttle.reserve(scope, "key") }
        val waits = List(10) {
            throttle.reserve(scope, "key")
            // 막힌 요청은 세지 않으므로 대기가 늘지 않는다
            repeat(3) { assertThrows(TooManyAttemptsException::class.java) { throttle.reserve(scope, "key") } }
            val blocked = assertThrows(TooManyAttemptsException::class.java) { throttle.reserve(scope, "key") }
            store.now = store.now.plus(blocked.retryAfter)
            blocked.retryAfter.toSeconds()
        }
        assertEquals(listOf<Long>(5, 10, 20, 40, 80, 160, 320, 640, 900, 900), waits)
    }

    @Test
    fun `attempts are forgotten a day after the first one`() {
        repeat(5) { throttle.reserve(ThrottleScope.ACCOUNT, "key") }
        store.now = store.now.plus(Duration.ofHours(24))
        repeat(5) { throttle.reserve(ThrottleScope.ACCOUNT, "key") }
        assertThrows(TooManyAttemptsException::class.java) { throttle.reserve(ThrottleScope.ACCOUNT, "key") }
    }

    /** 정리에 실패했다고 맞는 비밀번호나 이미 커밋한 확인을 실패로 바꾸지 않는다. */
    @Test
    fun `cleanup failures do not fail the request`() {
        val broken = object : ThrottleStore by store {
            override fun purge(): Int = throw DataAccessResourceFailureException("테스트 장애")
            override fun reset(scope: ThrottleScope, keyHash: String) = throw DataAccessResourceFailureException("테스트 장애")
            override fun refund(scope: ThrottleScope, keyHash: String) = throw DataAccessResourceFailureException("테스트 장애")
        }
        AttemptThrottle(broken).run {
            reserve(ThrottleScope.ACCOUNT, "key")
            reset(ThrottleScope.ACCOUNT, "key")
            refund(ThrottleScope.ADDRESS, "key")
        }
    }
}
