package foundry.domainlayer.auth.adapter.out.persistence

import foundry.domainlayer.auth.application.port.out.ThrottleScope
import foundry.domainlayer.auth.application.port.out.ThrottleStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import kotlin.jvm.optionals.getOrNull

/**
 * `auth_throttles`. 문장마다 바로 커밋되도록 트랜잭션 안에서 부르면 실패시킨다.
 *
 * `now()` 는 문장을 시작한 시각이라, 행 잠금을 기다린 문장이 방금 적힌 차단 시각을 미래로 볼 수 있다.
 * 잠금을 얻은 뒤의 시각인 `clock_timestamp()` 와 비교한다.
 */
@Repository
@Transactional(propagation = Propagation.NEVER)
class JdbcThrottleStore(private val jdbc: JdbcClient) : ThrottleStore {
    override fun reserve(scope: ThrottleScope, keyHash: String, delays: List<Int>): Duration? {
        // 창이 지났으면 1부터 다시 센다
        val expired = "t.window_started_at <= clock_timestamp() - $WINDOW"
        val failures = "CASE WHEN $expired THEN 1 ELSE t.failures + 1 END"
        val passed = jdbc
            .sql(
                """
                INSERT INTO auth_throttles AS t (scope, key_hash, failures, blocked_until)
                VALUES (:scope, :keyHash, 1, clock_timestamp() + ${delay("1")})
                ON CONFLICT (scope, key_hash) DO UPDATE
                SET failures = $failures,
                    blocked_until = clock_timestamp() + ${delay(failures)},
                    window_started_at = CASE WHEN $expired THEN clock_timestamp() ELSE t.window_started_at END
                WHERE t.blocked_until <= clock_timestamp()
                """,
            )
            .param("scope", scope.name)
            .param("keyHash", keyHash)
            .param("delays", delays.joinToString(",", "{", "}"))
            .update() == 1
        return if (passed) null else remaining(scope, keyHash)
    }

    override fun reset(scope: ThrottleScope, keyHash: String) {
        jdbc.sql("DELETE FROM auth_throttles WHERE scope = :scope AND key_hash = :keyHash")
            .param("scope", scope.name)
            .param("keyHash", keyHash)
            .update()
    }

    override fun refund(scope: ThrottleScope, keyHash: String) {
        jdbc.sql(
            """
            UPDATE auth_throttles SET failures = GREATEST(failures - 1, 0), blocked_until = clock_timestamp()
            WHERE scope = :scope AND key_hash = :keyHash
            """,
        )
            .param("scope", scope.name)
            .param("keyHash", keyHash)
            .update()
    }

    /** 여기서는 `now()` 를 쓴다. `clock_timestamp()` 는 인덱스 조건이 되지 못한다. */
    override fun purge(): Int = jdbc
        .sql(
            """
            DELETE FROM auth_throttles
            WHERE window_started_at <= now() - $WINDOW AND blocked_until <= now()
            """,
        )
        .update()

    /** 그 사이 차단이 풀렸거나 행이 지워졌으면 0 이다. */
    private fun remaining(scope: ThrottleScope, keyHash: String): Duration = jdbc
        .sql(
            """
            SELECT GREATEST(CEIL(EXTRACT(EPOCH FROM blocked_until - clock_timestamp()) * 1000), 0) AS millis
            FROM auth_throttles WHERE scope = :scope AND key_hash = :keyHash
            """,
        )
        .param("scope", scope.name)
        .param("keyHash", keyHash)
        .query { rs, _ -> Duration.ofMillis(rs.getLong("millis")) }
        .optional().getOrNull() ?: Duration.ZERO

    private companion object {
        const val WINDOW = "INTERVAL '24 hours'"

        /** 표의 [n] 번째 값. 표를 넘으면 마지막 값이다. */
        fun delay(n: String): String {
            val table = "CAST(:delays AS integer[])"
            return "($table)[LEAST($n, cardinality($table))] * INTERVAL '1 second'"
        }
    }
}
