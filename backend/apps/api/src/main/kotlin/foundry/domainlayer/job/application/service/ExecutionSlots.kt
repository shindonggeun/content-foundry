package foundry.domainlayer.job.application.service

import org.slf4j.LoggerFactory

/**
 * 동시에 실행할 수 있는 자리. 마지막 자리를 내주면 구독을 멈추고, 꽉 찼다가 비면 재개한다.
 *
 * 자리 수와 멈춤 요청을 같은 잠금에서 바꾼다. 나누면 재개가 멈춤보다 먼저 적용돼 빈 자리를 두고 계속 멈출 수 있다.
 */
class ExecutionSlots(size: Int) {
    private val log = LoggerFactory.getLogger(javaClass)
    private var free = size
    private var pause = {}
    private var resume = {}

    /** 구독을 시작하기 전에 한 번 부른다. */
    @Synchronized
    fun attach(pause: () -> Unit, resume: () -> Unit) {
        this.pause = pause
        this.resume = resume
    }

    /** consumer thread 만 부른다. 다른 스레드가 멈추면 poll 을 깨우는 신호가 남아 offset 확정이 빠질 수 있다. */
    @Synchronized
    fun tryReserve(): Slot? {
        if (free == 0) return null
        if (free == 1) {
            log.info("실행 자리가 모두 찼습니다. 구독을 멈춥니다")
            pause()
        }
        free--
        return Slot()
    }

    inner class Slot {
        private var held = true

        /** 여러 번 불러도 한 번만 반납한다. */
        fun release() {
            synchronized(this@ExecutionSlots) {
                if (!held) return
                held = false
                if (free++ == 0) {
                    log.info("실행 자리가 비었습니다. 구독을 재개합니다")
                    resume()
                }
            }
        }
    }
}
