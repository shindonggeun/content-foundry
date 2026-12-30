package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.global.error.kinds
import foundry.global.logging.withLogContext
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 수락한 작업을 실행 스레드에서 돌리고 lease 를 유지하다가 완료나 실패를 커밋한다.
 *
 * 둘 다 적지 못하면 heartbeat 가 멈춰 worker 가 죽은 것과 같아진다. lease 가 만료되면 [JobRecovery] 가 회수해
 * 다시 실행할지, 끝낼지, 사람에게 맡길지 정한다.
 *
 * @param heartbeat false 면 lease 를 잃었다
 * @param succeed false 면 lease 를 잃어 아무것도 쓰지 않았다
 * @param fail handler 가 던진 예외를 적는다. false 는 [succeed] 와 같다
 * @param heartbeatThreads 동시에 실행할 수 있는 작업 수. 모자라면 막힌 heartbeat 하나가 다른 작업의 것을 늦춘다
 */
class JobRunner(
    private val heartbeat: (AcceptedJob) -> Boolean,
    private val succeed: (AcceptedJob) -> Boolean,
    private val fail: (AcceptedJob, Throwable) -> Boolean,
    private val leaseTtl: Duration,
    private val heartbeatInterval: Duration,
    private val shutdownGrace: Duration,
    heartbeatThreads: Int,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 동시 실행 수는 자리가 제한한다. 고정 풀은 자리를 반납한 스레드가 끝나기 전에 온 다음 작업을 줄 세운다. */
    private val executions = Executors.newCachedThreadPool(threads("job"))
    private val heartbeats = scheduler(heartbeatThreads, "job-heartbeat")

    /** DB 를 부르지 않는다. 끝난 실행의 heartbeat 까지 막혀 [heartbeats] 의 스레드가 모두 찰 수 있어 따로 둔다. */
    private val expiries = scheduler(1, "job-lease-expiry")

    /** 이 뒤에 돌아온 실행은 interrupt 때문에 일을 마치지 못하고 돌아왔을 수 있다. */
    @Volatile
    private var closing = false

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
                log.warn("종료 전에 끝나지 않은 실행을 중단합니다. lease 가 만료되면 회수됩니다")
            }
        } finally {
            closing = true
            executions.shutdownNow()
            heartbeats.shutdownNow()
            expiries.shutdownNow()
        }
    }

    private inner class Execution(
        private val job: AcceptedJob,
        private val handler: JobHandler,
        private val slot: ExecutionSlots.Slot,
    ) : Runnable {
        private val lease = Lease()
        private lateinit var thread: Thread

        /**
         * true 면 뒤늦게 온 heartbeat 결과와 만료를 버린다. 스레드가 완료를 커밋하거나 다음 작업을 하고 있다.
         * [Lease.lost], [expiry], interrupt 와 함께 이 객체의 잠금으로 지킨다. DB 를 부르는 동안에는 잡지 않는다.
         */
        private var ended = false
        private var expiry: ScheduledFuture<*>? = null

        @Volatile
        private var extendedAt = 0L

        override fun run() {
            traced {
                thread = Thread.currentThread()
                var beats: ScheduledFuture<*>? = null
                var ran = false
                try {
                    // ACK 가 늦어 만료된 lease 로 시작하지 않는다
                    if (extend()) {
                        val interval = heartbeatInterval.toMillis()
                        beats = heartbeats.scheduleWithFixedDelay(::beat, interval, interval, TimeUnit.MILLISECONDS)
                        watchExpiry()
                        ran = true
                        finish(runCatching { handler.run(job, lease) }.exceptionOrNull())
                    } else {
                        log.warn("시작하기 전에 lease 를 잃어 실행하지 않습니다 jobId={}", job.id)
                    }
                } catch (failure: Throwable) {
                    val undone = if (ran) "작업의 결과를 적지 못했습니다" else "작업을 실행하지 못했습니다"
                    log.error("{}. lease 가 만료되면 회수됩니다 jobId={} cause={}", undone, job.id, failure.kinds())
                } finally {
                    synchronized(this) {
                        ended = true
                        expiry?.cancel(false)
                    }
                    beats?.cancel(false)
                    // lease 를 잃었을 때 건 interrupt 를 스레드에 남기지 않는다
                    Thread.interrupted()
                    slot.release()
                }
            }
        }

        /**
         * [failure] 가 null 이면 완료를 적는다. 완료를 적다가 난 예외는 커밋됐는지 알 수 없으므로 실패로 다시 적지 않는다.
         * lease 를 잃거나 종료할 때의 예외는 interrupt 때문일 수 있어 업무 실패로 적지 않는다.
         */
        private fun finish(failure: Throwable?) {
            if (failure != null) log.warn("작업이 예외로 끝났습니다 jobId={} cause={}", job.id, failure.kinds())
            val valid = synchronized(this) {
                ended = true
                !lease.lost && !closing
            }
            if (!valid) return log.warn("lease 를 잃었거나 종료 중이라 실행의 결과를 버립니다 jobId={}", job.id)
            val recorded = if (failure == null) succeed(job) else fail(job, failure)
            if (recorded) log.info("작업의 결과를 적었습니다 jobId={}", job.id)
            else log.warn("적기 전에 lease 를 잃어 결과를 버립니다 jobId={}", job.id)
        }

        /** 부르기 전의 시각을 남긴다. DB 는 그 뒤의 시각부터 lease 를 세므로 여기서 먼저 만료된다. */
        private fun extend(): Boolean {
            val calledAt = System.nanoTime()
            return heartbeat(job).also { if (it) extendedAt = calledAt }
        }

        private fun beat() {
            traced {
                if (synchronized(this) { ended || lease.lost }) return
                try {
                    if (!extend()) lose("heartbeat 가 거절됐습니다")
                } catch (failure: Throwable) {
                    // 늘어났는지 모를 뿐 잃은 것은 아니다. 밖으로 던지면 다음 주기가 없다
                    log.warn("heartbeat 를 보내지 못했습니다. 다음 주기에 다시 합니다 jobId={} cause={}", job.id, failure.kinds())
                }
            }
        }

        /** heartbeat 가 계속 실패하거나 DB 에서 막히면 거절이 오지 않아, 만료된 것을 시각으로만 알 수 있다. */
        private fun watchExpiry() {
            synchronized(this) {
                if (!ended && !lease.lost) expiry = expiries.schedule(::checkExpiry, untilExpiry(), TimeUnit.NANOSECONDS)
            }
        }

        private fun checkExpiry() {
            traced { if (untilExpiry() > 0) watchExpiry() else lose("heartbeat 를 보내지 못한 채 만료됐습니다") }
        }

        private fun untilExpiry() = leaseTtl.toNanos() - (System.nanoTime() - extendedAt)

        private fun lose(reason: String) {
            synchronized(this) {
                if (ended || lease.lost) return
                log.warn("lease 를 잃어 실행을 중단합니다. {} jobId={}", reason, job.id)
                lease.lost = true
                thread.interrupt()
            }
        }

        private inline fun traced(work: () -> Unit) = withLogContext(job.traceId, job.id, job.contentId, work = work)
    }

    private companion object {
        fun scheduler(size: Int, name: String) =
            ScheduledThreadPoolExecutor(size, threads(name)).apply { removeOnCancelPolicy = true }

        fun threads(name: String): (Runnable) -> Thread {
            val count = AtomicInteger()
            return { Thread(it, "$name-${count.incrementAndGet()}") }
        }
    }
}
