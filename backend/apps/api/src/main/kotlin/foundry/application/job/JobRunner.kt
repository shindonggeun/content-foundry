package foundry.application.job

import foundry.application.kinds
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 수락한 작업을 실행 스레드에서 돌리고 lease 를 유지하다가 완료를 커밋한다.
 *
 * 실패는 DB 에 적지 않는다. heartbeat 가 멈춘 RUNNING 은 worker 가 죽은 것과 같아 lease 회수 하나로 복구한다(#21).
 *
 * @param heartbeat false 면 lease 를 잃었다
 * @param succeed false 면 lease 를 잃어 아무것도 쓰지 않았다
 * @param heartbeatThreads 동시에 실행할 수 있는 작업 수. 모자라면 막힌 heartbeat 하나가 다른 작업의 것을 늦춘다
 */
class JobRunner(
    private val heartbeat: (AcceptedJob) -> Boolean,
    private val succeed: (AcceptedJob) -> Boolean,
    private val heartbeatInterval: Duration,
    private val shutdownGrace: Duration,
    heartbeatThreads: Int,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 동시 실행 수는 자리가 제한한다. 고정 풀은 자리를 반납한 스레드가 끝나기 전에 온 다음 작업을 줄 세운다. */
    private val executions = Executors.newCachedThreadPool(threads("job"))
    private val heartbeats = ScheduledThreadPoolExecutor(heartbeatThreads, threads("job-heartbeat"))
        .apply { removeOnCancelPolicy = true }

    /**
     * 바로 돌아온다. 실행이 끝나면 [slot] 을 반납한다.
     *
     * @throws java.util.concurrent.RejectedExecutionException 종료 중이다. [slot] 은 호출자가 반납한다
     */
    fun start(job: AcceptedJob, handler: JobHandler, slot: ExecutionSlots.Slot) =
        executions.execute(Execution(job, handler, slot))

    /** 실행 중인 작업을 기다리는 동안 heartbeat 를 계속 보낸다. 구독을 먼저 멈춘 뒤에 부른다. */
    override fun close() {
        executions.shutdown()
        try {
            if (!executions.awaitTermination(shutdownGrace.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("종료 전에 끝나지 않은 실행을 중단합니다. 작업은 RUNNING 으로 남습니다")
            }
        } finally {
            executions.shutdownNow()
            heartbeats.shutdownNow()
        }
    }

    private inner class Execution(
        private val job: AcceptedJob,
        private val handler: JobHandler,
        private val slot: ExecutionSlots.Slot,
    ) : Runnable {
        private val lease = Lease()
        private lateinit var thread: Thread

        /** 완료와 heartbeat 가 겹치지 않게 이 객체의 잠금으로 지킨다. true 면 heartbeat 의 결과를 버린다. */
        private var finished = false

        override fun run() {
            MDC.putCloseable("traceId", job.traceId).use {
                thread = Thread.currentThread()
                var beats: ScheduledFuture<*>? = null
                try {
                    // ACK 가 늦어 만료된 lease 로 시작하지 않는다
                    if (heartbeat(job)) {
                        val interval = heartbeatInterval.toMillis()
                        beats = heartbeats.scheduleWithFixedDelay(::beat, interval, interval, TimeUnit.MILLISECONDS)
                        handler.run(job, lease)
                        complete()
                    } else {
                        log.warn("시작하기 전에 lease 를 잃어 실행하지 않습니다 jobId={}", job.id)
                    }
                } catch (failure: Throwable) {
                    log.error("작업을 끝내지 못했습니다. RUNNING 으로 남습니다 jobId={} cause={}", job.id, failure.kinds())
                } finally {
                    synchronized(this) { finished = true }
                    beats?.cancel(false)
                    // lease 를 잃었을 때 건 interrupt 를 스레드에 남기지 않는다
                    Thread.interrupted()
                    slot.release()
                }
            }
        }

        private fun complete() = synchronized(this) {
            finished = true
            when {
                lease.lost -> log.warn("lease 를 잃은 실행의 결과를 버립니다 jobId={}", job.id)
                succeed(job) -> log.info("작업을 끝냈습니다 jobId={}", job.id)
                else -> log.warn("끝내기 전에 lease 를 잃어 결과를 버립니다 jobId={}", job.id)
            }
        }

        private fun beat() {
            MDC.putCloseable("traceId", job.traceId).use {
                synchronized(this) {
                    if (finished || lease.lost) return
                    try {
                        if (heartbeat(job)) return
                        log.warn("lease 를 잃어 실행을 중단합니다 jobId={}", job.id)
                        lease.lost = true
                        thread.interrupt()
                    } catch (failure: Throwable) {
                        // 늘어났는지 모를 뿐 잃은 것은 아니다. 밖으로 던지면 다음 주기가 없다
                        log.warn("heartbeat 를 보내지 못했습니다. 다음 주기에 다시 합니다 jobId={} cause={}", job.id, failure.kinds())
                    }
                }
            }
        }
    }

    private companion object {
        fun threads(name: String): (Runnable) -> Thread {
            val count = AtomicInteger()
            return { Thread(it, "$name-${count.incrementAndGet()}") }
        }
    }
}
