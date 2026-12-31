package foundry.domainlayer.job.adapter.out.persistence

import foundry.domainlayer.job.application.port.out.PauseTransition
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.port.out.ProviderSubmissionGate
import foundry.domainlayer.job.application.port.out.kind
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.ProductionPausePolicy
import foundry.domainlayer.job.domain.model.ProductionStep
import foundry.global.transaction.requireNoTransaction
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import javax.sql.DataSource

@Repository
class JdbcProductionPauseStore(
    private val jdbc: JdbcClient,
    private val dataSource: DataSource,
    private val transaction: TransactionTemplate,
) : ProductionPauseStore, ProviderSubmissionGate {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun active(): Set<ProductionPause> = active(jdbc)

    private fun active(client: JdbcClient): Set<ProductionPause> = client.sql(
        "SELECT scope, channel_id, provider FROM production_pause_state WHERE paused",
    ).query { rs, _ ->
        when (val kind = rs.getString("scope")) {
            "GLOBAL" -> ProductionPause.Global
            "CHANNEL" -> ProductionPause.Channel(rs.getObject("channel_id", UUID::class.java))
            "PROVIDER" -> ProductionPause.Provider(rs.getString("provider"))
            "PUBLICATION" -> ProductionPause.Publication
            else -> error("알 수 없는 정지 범위: $kind")
        }
    }.list().toSet()

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockStart(channelId: UUID): ProductionPausePolicy {
        for (scope in listOf(ProductionPause.Global, ProductionPause.Channel(channelId))) {
            jdbc.sql("SELECT pg_advisory_xact_lock_shared(hashtextextended(?, 0))")
                .param(scope.lockKey()).query { _, _ -> Unit }.single()
        }
        // 잠금을 기다린 동안 커밋된 정지까지 보도록 별도 문장으로 읽는다.
        return ProductionPausePolicy(active())
    }

    private fun channelOf(client: JdbcClient, jobId: UUID): UUID? =
        client.sql("SELECT channel_id FROM jobs WHERE id = ?")
            .param(jobId).query(UUID::class.java).optional().orElse(null)

    override fun <T : Any> withSubmission(
        jobId: UUID,
        provider: String,
        reserve: (Boolean) -> T,
        submit: (T) -> Unit,
    ): T {
        requireNoTransaction()
        val step = ProductionStep.Submit(ProductionPause.Provider(provider))
        // 제출 중에는 트랜잭션 없이 이 세션의 공유 잠금만 유지한다. 아직 정지 행이 없는 범위도 보호한다.
        dataSource.connection.use { connection ->
            check(connection.autoCommit)
            val session = JdbcClient.create(SingleConnectionDataSource(connection, true))
            val channel = checkNotNull(channelOf(session, jobId)) { "제출할 작업의 채널을 찾지 못했습니다" }
            val scopes = listOf(ProductionPause.Global, ProductionPause.Channel(channel), step.provider)
            val held = mutableListOf<String>()
            try {
                for (scope in scopes) {
                    held.add(scope.lockKey())
                    session.sql("SELECT pg_advisory_lock_shared(hashtextextended(?, 0))")
                        .param(held.last()).query { _, _ -> Unit }.single()
                }
                // 잠금을 기다린 사이 커밋된 정지까지 보도록 별도 문장으로 읽는다.
                val allowed = ProductionPausePolicy(active(session)).blockers(channel, step).isEmpty()
                // 잠금을 가진 세션에서 원장 트랜잭션까지 처리한다. 동시 제출마다 두 번째 풀 연결을 기다리지 않는다.
                check(!TransactionSynchronizationManager.hasResource(dataSource))
                TransactionSynchronizationManager.bindResource(dataSource, ConnectionHolder(connection))
                val decision = try {
                    checkNotNull(transaction.execute { reserve(allowed) })
                } finally {
                    TransactionSynchronizationManager.unbindResource(dataSource)
                }
                requireNoTransaction()
                check(connection.autoCommit)
                if (allowed) submit(decision)
                return decision
            } finally {
                try {
                    for (key in held.asReversed()) {
                        check(session.sql("SELECT pg_advisory_unlock_shared(hashtextextended(?, 0))")
                            .param(key).query(Boolean::class.java).single())
                    }
                } catch (failure: Throwable) {
                    // 잠금이 남을 수 있는 세션은 재사용하지 않는다.
                    runCatching { connection.abort { it.run() } }.onFailure(failure::addSuppressed)
                    // 공급사의 응답이나 예약 실패를 정리 오류로 덮지 않는다.
                    log.error("정지 잠금을 해제하지 못해 연결을 종료했습니다 jobId={}", jobId, failure)
                }
            }
        }
    }

    private fun ProductionPause.lockKey() = "production-pause:$kind:" + when (this) {
        is ProductionPause.Channel -> id.toString()
        is ProductionPause.Provider -> code
        else -> ""
    }

    override fun holdChannel(channelId: UUID): Boolean = jdbc
        .sql("SELECT id FROM channels WHERE id = :channelId FOR KEY SHARE")
        .param("channelId", channelId)
        .query(UUID::class.java)
        .optional().isPresent

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockChange(scope: ProductionPause) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
            .param(scope.lockKey()).query { _, _ -> Unit }.single()
    }

    @Transactional
    override fun change(scope: ProductionPause, paused: Boolean): PauseTransition? {
        lockChange(scope)
        // 최초 재개도 비활성 행을 만든다. 이후에는 같은 행을 잠근 뒤 최신 상태와 비교한다.
        return jdbc.sql(
            """
            INSERT INTO production_pause_state AS current_state (id, scope, channel_id, provider, paused, revision)
            VALUES (:id, :scope, :channel, :provider, :paused, CASE WHEN :paused THEN 1 ELSE 0 END)
            ON CONFLICT (scope, channel_id, provider) DO UPDATE
                SET paused = EXCLUDED.paused, revision = current_state.revision + 1
                WHERE current_state.paused <> EXCLUDED.paused
            RETURNING id, revision
            """,
        )
            .param("id", UUID.randomUUID())
            .param("scope", scope.kind)
            .param("channel", (scope as? ProductionPause.Channel)?.id)
            .param("provider", (scope as? ProductionPause.Provider)?.code)
            .param("paused", paused)
            .query { rs, _ -> PauseTransition(rs.getObject("id", UUID::class.java), rs.getLong("revision")) }
            .optional().orElse(null)?.takeIf { it.revision > 0 }
    }
}
