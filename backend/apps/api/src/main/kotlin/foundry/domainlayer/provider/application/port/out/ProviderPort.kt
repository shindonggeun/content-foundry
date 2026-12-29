package foundry.domainlayer.provider.application.port.out

import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.ProviderUnavailableException
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException

/**
 * 외부 공급사 호출. DB 트랜잭션 밖에서 부른다.
 *
 * 요청 키 하나에 [submit] 은 한 번만 부른다. [ProviderRejectedException] 만 접수되지 않은 것이 확실하고,
 * 여기에 적지 않은 예외도 모두 결과 불명으로 본다. 다시 제출하지 않고 [find] 로 확인한다.
 */
interface ProviderPort {
    fun capabilities(): Set<Capability>

    /** 예산 예약에 쓸 값과 실제로 부를 곳을 적는다. 외부 호출과 부작용이 없다. */
    fun prepare(request: ProviderRequest): PreparedRequest

    /**
     * @throws ProviderRejectedException 접수되지 않았다. 다시 하려면 새 요청 키를 쓴다
     * @throws ProviderResponseLostException 접수됐는지 알 수 없다
     */
    fun submit(prepared: PreparedRequest): Submission

    /**
     * @throws ProviderUnavailableException 조회만 실패했다. 다시 불러도 된다
     * @throws UnknownProviderRequestException 공급사가 모르는 요청이다
     */
    fun poll(ref: ProviderRequestRef): ProviderStatus

    /**
     * 끝난 요청의 결과. 실패한 요청은 결과물이 비어 있고 영수증만 있다. 예외는 [poll] 과 같고,
     * 끝나지 않았으면 IllegalStateException 이다.
     */
    fun collect(ref: ProviderRequestRef): ProviderResult

    /**
     * 요청 키로 접수 기록을 찾는다. null 만으로 제출하지 않았다고 판단하지 않는다.
     * @throws ProviderUnavailableException 조회만 실패했다. 다시 불러도 된다
     */
    fun find(requestKey: String): Submission?
}
