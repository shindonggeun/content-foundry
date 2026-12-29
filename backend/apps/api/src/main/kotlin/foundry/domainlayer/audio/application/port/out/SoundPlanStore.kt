package foundry.domainlayer.audio.application.port.out

import foundry.domainlayer.audio.domain.model.NewSoundPlan
import foundry.domainlayer.audio.domain.model.SoundPlan
import foundry.domainlayer.audio.domain.model.SoundRights
import java.time.Instant
import java.util.UUID

interface SoundPlanStore {
    fun revisionBelongs(contentId: UUID, revisionId: UUID): Boolean

    fun findLatest(revisionId: UUID): SoundPlan?

    /** 콘텐츠의 계획 중 음악이 있는 마지막 것이 쓴 음악. revision 은 가리지 않는다. */
    fun latestMusicOf(contentId: UUID): UUID?

    /** [exceptContentId] 를 뺀 콘텐츠마다 마지막 계획만 센, 음악별로 마지막에 쓴 시각. */
    fun lastMusicUse(channelId: UUID, exceptContentId: UUID): Map<UUID, Instant>

    /** 콘텐츠의 다음 계획으로 넣는다. 콘텐츠를 잠근 트랜잭션에서만 부른다. */
    fun insert(plan: NewSoundPlan): SoundPlan

    /**
     * 계획에 든 소리를 순서대로. 만료는 [at] 과 DB 시각 중 늦은 쪽으로 본다. 이 채널의 계획이 아니면 null.
     */
    fun findRights(channelId: UUID, planId: UUID, at: Instant?): List<SoundRights>?
}
