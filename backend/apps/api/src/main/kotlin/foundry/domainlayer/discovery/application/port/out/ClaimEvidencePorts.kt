package foundry.domainlayer.discovery.application.port.out

import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import java.util.UUID

/** 채널과 주제에 속한 불변 조사 회차. 없거나 다른 채널이면 null. */
fun interface ClaimPackReader {
    fun find(revision: ResearchRevision): ClaimPack?
}

/**
 * 저장된 원문 버전과 해당 위치의 검토 기록만 일괄 조회한다. 검색 결과나 모델의 답을 원문으로 합성하지 않는다.
 * 같은 원자료의 버전과 재인용은 같은 originId를 유지한다. 지지뿐 아니라 반박 위치도 빠짐없이 대조한다.
 * 없는 버전은 생략하고, 조회 자체가 실패하면 예외를 전파한다. 원격 호출이나 URL 재접속은 하지 않는다.
 */
fun interface EvidenceReviewReader {
    fun find(revision: ResearchRevision, keys: Set<EvidenceKey>): Collection<SourceReview>
}

/** 신뢰하는 내부 호출자가 새 조사 회차와 해당 원문 검토를 한 번에 저장한다. */
fun interface ClaimPackWriter {
    fun save(pack: ClaimPack, reviews: Collection<SourceReview>)

    /** 지정한 파일 연결도 같은 트랜잭션의 봉인 전에 저장한다. */
    fun save(pack: ClaimPack, reviews: Collection<SourceReview>, assets: Collection<ClaimEvidenceAsset>) {
        require(assets.isEmpty()) { "Claim evidence assets are unsupported by this writer" }
        save(pack, reviews)
    }
}

/** 위치는 묶음 안의 1부터 시작하는 주장과 근거 순번이다. ID는 연결 행의 고유 ID다. */
data class ClaimEvidenceAsset(val id: UUID, val claimPosition: Int, val evidencePosition: Int, val assetId: UUID)

fun interface ClaimEvidenceAssetReader {
    /** 해당 채널과 주제의 봉인된 회차에서 위치 순서로 읽는다. 없는 회차나 연결은 빈 목록이다. */
    fun findAssets(revision: ResearchRevision): List<ClaimEvidenceAsset>
}
