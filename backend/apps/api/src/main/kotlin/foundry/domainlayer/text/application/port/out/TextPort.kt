package foundry.domainlayer.text.application.port.out

import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRequest
import java.time.Duration

/**
 * 글을 바로 흘려 받는 공급사. 접수와 조회가 나뉜 작업용 [foundry.application.provider.ProviderPort] 와 따로 둔다(ADR-045).
 * 시간 제한은 부르는 쪽이 정하고 [TextStream.close] 로 끊는다. 부르기 전과 [TextEvent.NextRound] 마다
 * [TextLimitStore.remainingPause] 를 보고, [TextEvent.Failed.limit] 를 받으면 [TextLimitStore.pause] 로 남긴다.
 */
interface TextPort {
    val provider: TextProvider
    val model: String

    /**
     * 바로 돌아온다. 한 번 부르면 공급사 요청은 많아야 한 번 나가고, 실패는 [TextStream.next] 로 알린다.
     * DB 트랜잭션 안에서 부르면 예외를 던진다. 답을 받는 동안 연결을 잡고, 롤백하면 부른 기록이 사라진다.
     */
    fun start(request: TextRequest): TextStream
}

interface TextStream : AutoCloseable {
    /** [wait] 안에 사건이 없으면 null. 끝 사건(Completed, ToolCalls, Failed, Lost)은 한 번만 나오고 그 뒤는 null 이다. */
    fun next(wait: Duration): TextEvent?

    /**
     * 여러 번 불러도 된다. 아직 보내지 않았으면 보내지 않고, 보냈으면 그 요청만 취소한다.
     * 토큰을 갱신하는 스레드를 interrupt 하지 않는다. 갱신 중에 끊으면 refresh token 을 잃는다.
     */
    override fun close()
}
