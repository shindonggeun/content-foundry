package foundry.domainlayer.render.application.port.out

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.render.domain.model.MusicUse
import java.util.UUID

/** 제작마다 하나인 완성본의 기록. */
interface RenderStore {
    /** 이 제작의 완성본을 이미 적었는지. 잠그지 않는다. */
    fun exists(production: Production): Boolean

    /**
     * 완성본을 적는다. `assets` 행을 넣은 트랜잭션에서, 제작이 유효한지 먼저 확인하고 부른다.
     * DB 는 이 제작의 합성 작업이 만든 확정한 MP4 인지만 본다. 이미 있으면 제약 위반이다.
     *
     * @param timelineSha256 소리 계획까지 적용한 타임라인의 해시
     * @param recordJson 실행기가 완성본을 검사하고 남긴 기록. JSON object 다. [music] 을 더해 저장한다
     */
    fun insert(production: Production, jobId: UUID, assetId: UUID, timelineSha256: String, recordJson: String, music: MusicUse)
}
