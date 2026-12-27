package foundry.application.audio

import java.time.Instant
import java.util.UUID

/** 음성과 장면에서 정해지는 계획의 입력. 시각은 영상의 시작부터 센다. */
data class SoundPlanRequest(
    val mood: String,
    val durationMs: Int,
    /** 내레이션의 통합 음량(LUFS). 소수점은 내린다. */
    val narrationLufs: Int,
    /** 전환이 있는 장면의 시작. */
    val transitionStartsMs: List<Int>,
    val emphasisStartsMs: List<Int>,
)

/** 필드의 뜻은 렌더 타임라인과 같다. [durationMs] 는 파일의 길이다. */
data class PlannedSound(val trackId: UUID, val assetId: UUID, val startMs: Int, val durationMs: Int, val gainDb: Int)

/** 콘텐츠의 소리 계획. [music] 과 [effects] 가 모두 비면 소리를 더하지 않는다는 기록이다. */
data class SoundPlan(
    val id: UUID,
    val contentId: UUID,
    val revisionId: UUID,
    /** 콘텐츠 안에서 1부터 오른다. */
    val planNo: Int,
    val inputHash: String,
    val music: PlannedSound?,
    /** 시작 순서. */
    val effects: List<PlannedSound>,
)

class NewSoundPlan(
    val channelId: UUID,
    val contentId: UUID,
    val revisionId: UUID,
    val inputHash: String,
    val music: PlannedSound?,
    val effects: List<PlannedSound>,
)

enum class RightsBlockReason { UNCONFIRMED, NOT_PUBLISHABLE, EXPIRED }

/** 공개를 막는 트랙. [expiredAt] 은 [RightsBlockReason.EXPIRED] 에만 있다. */
class RightsBlocker(
    val trackId: UUID,
    val assetId: UUID,
    val title: String,
    val reason: RightsBlockReason,
    val expiredAt: Instant?,
)

/** 계획에 든 소리 하나와 그 트랙의 마지막 권리 기록. */
class SoundRights(val trackId: UUID, val assetId: UUID, val title: String, val rights: RightsRecord?)

/**
 * [blockers] 는 트랙마다 하나다. 나머지는 [blockers] 가 비어 있을 때만 쓰고, 음악, 효과음 시작 순서이며 겹치면 처음 것만 남긴다.
 * [attributions] 는 설명란에 적을 문구, [rightsRecordIds] 는 최종 영상 승인 해시에 넣을 권리 기록이다.
 */
class SoundPlanCheck(
    val blockers: List<RightsBlocker>,
    val attributions: List<String>,
    val rightsRecordIds: List<UUID>,
)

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
