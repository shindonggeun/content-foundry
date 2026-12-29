package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.EventPublisher
import foundry.domainlayer.job.application.port.out.OutboxStore
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.UUID

/**
 * outbox 의 이벤트를 broker 로 보낸다. 트랜잭션 밖에서 부른다.
 *
 * 보내지 못한 행은 고치지 않는다. claim 이 만료되면 같은 eventId 로 다시 나가고, 중복은 inbox 가 거른다.
 */
class OutboxRelay(
    private val outbox: OutboxStore,
    private val publisher: EventPublisher,
    private val batchSize: Int,
    private val claimTtl: Duration,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 한 묶음을 보내고 잡은 행 수를 돌려준다. */
    fun publishDue(): Int {
        val token = UUID.randomUUID()
        val started = System.nanoTime()
        val events = outbox.claimDue(token, batchSize, claimTtl)
        if (events.isEmpty()) return 0
        val acked = publisher.publish(events, SEND_WINDOW.minusNanos(System.nanoTime() - started))
        if (acked.isNotEmpty()) {
            val lost = acked.size - outbox.markSent(token, acked)
            if (lost > 0) log.warn("발행하는 동안 다른 relay 가 다시 잡은 이벤트가 있습니다. 중복 발행됩니다 count={}", lost)
        }
        return events.size
    }

    private companion object {
        /**
         * claim 뒤 이 시간이 지나면 새로 보내지 않는다. 기본 claim-ttl 60초는 이 값에 마지막 전송 25초와
         * SENT 갱신 15초(연결 대기 5초, 쿼리 10초)를 더한 값이다. 더 짧으면 중복 발행이 는다.
         */
        val SEND_WINDOW: Duration = Duration.ofSeconds(20)
    }
}
