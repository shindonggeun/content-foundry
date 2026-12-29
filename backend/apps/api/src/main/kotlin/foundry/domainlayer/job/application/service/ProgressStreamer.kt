package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.application.service.AuthService
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.job.application.port.out.ContentProgressStore
import foundry.domainlayer.job.domain.model.ContentProgress
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.kinds
import foundry.global.stream.HEARTBEAT_AFTER
import foundry.global.stream.LongStreams
import foundry.global.stream.StreamConnection
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import java.util.UUID
import java.util.concurrent.Semaphore
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** 콘텐츠의 진행을 받는 클라이언트. 쓰지 못하면 예외를 던진다. */
interface ProgressClient {
    /** 응답을 시작한다. 끊기면 [retry] 뒤에 다시 연결하게 한다. */
    fun open(retry: Duration)

    fun snapshot(progress: ContentProgress)

    /** 오래 쓴 것이 없을 때 중간의 프록시가 끊지 않게 보낸다. */
    fun heartbeat()
}

/**
 * 콘텐츠의 진행이 바뀔 때마다 지금 상태 전체를 보낸다. 지난 변경을 재생하지 않으므로 다시 연결해도 놓친 것이 없다(ADR-058).
 *
 * 요청 스레드에서 끝까지 돌고, DB 연결은 [TICK] 마다 읽을 때만 잡는다. 기다리거나 쓰는 동안 잡고 있으면 스트림 몇 개가
 * API 의 연결을 모두 쓴다. 끊은 이유는 알리지 않는다. 다시 연결하면 보통의 401 이나 404 를 받는다.
 */
@Service
@Profile("api")
class ProgressStreamer(
    private val store: ContentProgressStore,
    private val auth: AuthService,
    private val time: TimeSource = TimeSource.Monotonic,
    private val pause: (Duration) -> Unit = { Thread.sleep(it.inWholeMilliseconds) },
) : LongStreams {
    private val log = LoggerFactory.getLogger(javaClass)
    private val slots = Semaphore(MAX_STREAMS)

    @Volatile
    override var stopping = false

    /**
     * 클라이언트가 이미 가진 [knownId] 가 지금의 [ContentProgress.id] 면 바뀔 때까지 보내지 않는다. 다른 값은 틀렸거나 오래된 것이므로
     * 가리지 않고 지금 상태를 보낸다.
     * @throws ResourceNotFoundException 콘텐츠가 없거나 채널의 멤버가 아니다. [client] 에 쓰기 전이다
     */
    fun stream(session: Session, contentId: UUID, knownId: String?, client: ProgressClient) {
        val current = find(session, contentId)
        val connection = StreamConnection(client, time)
        if (!slots.tryAcquire()) {
            connection.send {
                open(RETRY_WHEN_FULL)
                snapshot(current)
            }
            return
        }
        try {
            if (connection.send { open(RETRY) }) follow(session, current, knownId, connection)
        } finally {
            slots.release()
        }
    }

    /** 스트림을 열지 않고 볼 수 있는지만 확인한다. */
    fun requireVisible(session: Session, contentId: UUID) {
        find(session, contentId)
    }

    private fun find(session: Session, contentId: UUID): ContentProgress =
        store.findByMember(contentId, session.actor.userId) ?: throw ResourceNotFoundException()

    private fun follow(
        session: Session, first: ContentProgress, knownId: String?, connection: StreamConnection<ProgressClient>,
    ) {
        val startedAt = time.markNow()
        var readAt = startedAt
        var current = first
        var sentId = knownId
        while (true) {
            val connected = when {
                current.id != sentId -> connection.send { snapshot(current) }
                connection.idle >= HEARTBEAT_AFTER -> connection.send { heartbeat() }
                else -> true
            }
            if (!connected) return
            sentId = current.id
            pause(TICK)
            if (stopping || startedAt.elapsedNow() >= MAX_TOTAL) return
            try {
                current = read(session, first.contentId) ?: return
                readAt = time.markNow()
            } catch (e: RuntimeException) {
                // 권한을 확인하지 못한 동안에는 아는 것도 다시 보내지 않는다
                if (readAt.elapsedNow() >= MAX_UNREAD) {
                    log.warn("진행을 읽지 못해 스트림을 닫습니다 cause={}", e.kinds())
                    return
                }
            }
        }
    }

    /** 세션이나 멤버십을 잃었으면 null. 세션을 나중에 보므로, 끝난 뒤의 변경은 읽었더라도 보내지 않는다. */
    private fun read(session: Session, contentId: UUID): ContentProgress? =
        store.findByMember(contentId, session.actor.userId)?.takeIf { auth.isUsable(session) }

    internal companion object {
        /** 스트림마다 요청 스레드 하나를 쓴다. Tomcat 의 200개 중 답변, 파일, 큰 본문이 쓰는 31개와 합쳐도 절반이 안 된다. */
        const val MAX_STREAMS = 50
        val RETRY = 3.seconds
        val RETRY_WHEN_FULL = 10.seconds
        val TICK = 1.seconds
        val MAX_UNREAD = 20.seconds
        val MAX_TOTAL = 10.minutes
    }
}
