package foundry.adapter.persistence

import foundry.application.text.LimitKind
import foundry.application.text.TextLimitStore
import foundry.application.text.TextProvider
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Duration
import kotlin.jvm.optionals.getOrNull

/** `text_provider_pauses`. 시각은 DB 서버 기준이다. */
@Repository
class JdbcTextLimitStore(private val jdbc: JdbcClient) : TextLimitStore {
    override fun remainingPause(provider: TextProvider): Duration? = jdbc
        .sql(
            """
            SELECT CEIL(EXTRACT(EPOCH FROM paused_until - t) * 1000) AS millis
            FROM text_provider_pauses, clock_timestamp() AS t
            WHERE provider = :provider AND paused_until > t
            """,
        )
        .param("provider", provider.name)
        .query { rs, _ -> Duration.ofMillis(rs.getLong("millis")) }
        .optional().getOrNull()

    /** 시각을 한 번만 읽는다. 두 번 읽으면 24시간짜리가 `text_provider_pauses_window` 를 조금 넘는다. */
    override fun pause(provider: TextProvider, kind: LimitKind, duration: Duration) {
        jdbc.sql(
            """
            INSERT INTO text_provider_pauses AS p (provider, reason, limited_at, paused_until)
            SELECT :provider, :reason, t, t + :seconds * INTERVAL '1 second' FROM clock_timestamp() AS t
            ON CONFLICT (provider) DO UPDATE
            SET reason = CASE WHEN EXCLUDED.paused_until >= p.paused_until THEN EXCLUDED.reason ELSE p.reason END,
                limited_at = EXCLUDED.limited_at,
                paused_until = GREATEST(p.paused_until, EXCLUDED.paused_until)
            """,
        )
            .param("provider", provider.name)
            .param("reason", kind.name)
            .param("seconds", duration.toSeconds())
            .update()
    }
}
