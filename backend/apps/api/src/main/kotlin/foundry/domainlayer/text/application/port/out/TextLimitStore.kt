package foundry.domainlayer.text.application.port.out

import foundry.domainlayer.text.domain.model.LimitKind
import foundry.domainlayer.text.domain.model.TextProvider
import java.time.Duration

/** 공급사별로 새 요청을 멈춘 기간. 서버를 여러 개 띄워도 함께 지킨다. */
interface TextLimitStore {
    /** 멈춘 동안 남은 시간. 멈추지 않았으면 null. */
    fun remainingPause(provider: TextProvider): Duration?

    /** [duration] 동안 멈춘다. 더 늦은 시각까지 이미 멈췄으면 그대로 둔다. 롤백에 묻히지 않게 트랜잭션 밖에서 부른다. */
    fun pause(provider: TextProvider, kind: LimitKind, duration: Duration)
}
