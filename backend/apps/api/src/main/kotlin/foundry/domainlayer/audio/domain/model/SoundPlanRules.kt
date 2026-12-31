package foundry.domainlayer.audio.domain.model

import foundry.global.hash.stableHash
import java.time.Instant
import java.util.UUID
import kotlin.math.ceil

/** 내레이션이 음악보다 이만큼 크게 들리게 한다. 렌더는 12 LU 보다 작으면 거절한다(ADR-044). */
const val TARGET_VOICE_OVER_MUSIC_LU = 15
const val EFFECT_GAIN_DB = -12

/** 효과음은 영상이 끝나기 이만큼 전에 끝나야 한다. 프레임으로 반올림해도 잘리지 않는다. */
const val EFFECT_END_MARGIN_MS = 100

private val GAIN_DB = -40..0
private val PLAN_DURATION_MS = 1..60_000
private val NARRATION_LUFS = -70..0
private const val MAX_TRANSITIONS = 59
private const val MAX_EMPHASES = 60

/** 계획할 수 없는 이유. 이름은 `transitionStartsMs/0` 처럼 앞의 `/` 를 뺀 JSON Pointer 다. 문제가 없으면 비어 있다. */
fun SoundPlanRequest.problems(): Map<String, String> = buildMap {
    if (mood != null && (mood.length > MOOD_MAX_LENGTH || !MOOD.matches(mood))) put("mood", "형식이 올바르지 않습니다")
    if (durationMs !in PLAN_DURATION_MS) {
        put("durationMs", "${PLAN_DURATION_MS.first}~${PLAN_DURATION_MS.last}ms 여야 합니다")
    }
    if (narrationLufs != null && narrationLufs !in NARRATION_LUFS) {
        put("narrationLufs", "${NARRATION_LUFS.first}~${NARRATION_LUFS.last} LUFS 여야 합니다")
    }
    fun check(name: String, starts: List<Int>, maxCount: Int, first: Int) {
        if (starts.size > maxCount) put(name, "${maxCount}개까지입니다")
        starts.forEachIndexed { index, start ->
            if (start < first || start >= durationMs) put("$name/$index", "${first}ms 부터 영상이 끝나기 전까지여야 합니다")
        }
    }
    // 첫 장면에는 앞 장면이 없어 0 에 전환이 올 수 없다
    check("transitionStartsMs", transitionStartsMs, MAX_TRANSITIONS, first = 1)
    check("emphasisStartsMs", emphasisStartsMs, MAX_EMPHASES, first = 0)
}

/** 입력 해시 `sound-plan-v1`. 고르는 규칙이나 음량을 바꾸면 접두어를 올려 저장된 계획을 다시 쓰지 않게 한다. 비운 값은 빈 글자로 적는다. */
fun soundPlanInputHash(request: SoundPlanRequest): String {
    val parts = buildList {
        add("sound-plan-v1")
        addAll(listOf("mood", request.mood.orEmpty(), "durationMs", "${request.durationMs}"))
        addAll(listOf("narrationLufs", request.narrationLufs?.toString().orEmpty()))
        addAll(listOf("transitionStartsMs", "${request.transitionStartsMs.size}"))
        addAll(request.transitionStartsMs.map { "$it" })
        addAll(listOf("emphasisStartsMs", "${request.emphasisStartsMs.size}"))
        addAll(request.emphasisStartsMs.map { "$it" })
    }
    return stableHash(*parts.toTypedArray())
}

fun musicGainDb(narrationLufs: Int, musicLufs: Int): Int =
    (narrationLufs - TARGET_VOICE_OVER_MUSIC_LU - musicLufs).coerceIn(GAIN_DB)

/**
 * 렌더가 [music] 이 목소리를 가린다고 거절했을 때 다시 계획할 입력. 모자란 크기 [shortLu] 를 올림해 그만큼 낮춘다.
 * 크기를 모르거나 그만큼 낮출 수 없으면 음악 없이 계획한다.
 * 아주 조용한 음악은 음량이 0 dB 로 잘려 있어 덜 낮아질 수 있다. 그러면 렌더가 다시 거절해 음악이 빠진다.
 */
fun SoundPlanRequest.quieter(music: PlannedSound, shortLu: Double?): SoundPlanRequest {
    val cut = shortLu?.let { ceil(it).toInt() }?.takeIf { music.gainDb - it in GAIN_DB }
    return copy(narrationLufs = cut?.let { narrationLufs?.minus(it) }?.takeIf { it in NARRATION_LUFS })
}

/**
 * 이 콘텐츠가 쓰던 [previous] 를 유지하고, 없으면 쓴 지 가장 오래된 것을 고른다. 쓴 적이 없는 것이 가장 앞이다.
 * ID 는 글자로 비교한다. `UUID.compareTo` 는 부호 있는 비교라 PostgreSQL 의 순서와 다르다.
 */
fun selectMusic(candidates: List<AudioTrack>, previous: UUID?, lastUsed: Map<UUID, Instant>): AudioTrack? =
    candidates.find { it.id == previous }
        ?: candidates.minWithOrNull(compareBy<AudioTrack, Instant?>(nullsFirst()) { lastUsed[it.id] }.thenBy { "${it.id}" })

/** 같은 입력의 앞 계획이 쓰던 [previous] 를 유지하고, 없으면 가장 먼저 등록한 것을 고른다. */
fun selectEffect(candidates: List<AudioTrack>, purpose: EffectPurpose, previous: Set<UUID> = emptySet()): AudioTrack? =
    candidates.filter { it.effectPurpose == purpose }
        .minWithOrNull(compareBy({ it.id !in previous }, { it.createdAt }, { "${it.id}" }))

/** 시작 순서로 놓는다. 앞 효과음과 겹치거나 영상이 끝나기 전에 끝나지 않는 것은 버린다. 같은 시각이면 강조가 남는다. */
fun placeEffects(request: SoundPlanRequest, transition: AudioTrack?, emphasis: AudioTrack?): List<PlannedSound> {
    val points = request.emphasisStartsMs.map { it to emphasis } + request.transitionStartsMs.map { it to transition }
    val placed = mutableListOf<PlannedSound>()
    // 같은 시각의 순서를 지키는 안정 정렬이다
    points.sortedBy { it.first }.forEach { (startMs, track) ->
        if (track == null) return@forEach
        val free = placed.lastOrNull()?.let { it.startMs + it.durationMs } ?: 0
        if (startMs >= free && startMs + track.durationMs + EFFECT_END_MARGIN_MS <= request.durationMs) {
            placed += PlannedSound(track.id, track.assetId, startMs, track.durationMs, EFFECT_GAIN_DB)
        }
    }
    return placed
}

/** 쓸 수 없는 이유. 쓸 수 있으면 null. */
fun RightsRecord?.blockReason(): RightsBlockReason? = when {
    this == null -> RightsBlockReason.UNCONFIRMED
    decision != RightsDecision.CLEARED -> RightsBlockReason.NOT_PUBLISHABLE
    expired -> RightsBlockReason.EXPIRED
    else -> null
}

fun checkRights(sounds: List<SoundRights>) = SoundPlanCheck(
    blockers = sounds.distinctBy { it.trackId }.mapNotNull { sound ->
        sound.rights.blockReason()?.let {
            // 만료 시각은 CLEARED 기록에만 있다
            RightsBlocker(sound.trackId, sound.assetId, sound.title, it, sound.rights?.expiresAt)
        }
    },
    attributions = sounds.mapNotNull { it.rights?.attributionText }.distinct(),
    rightsRecordIds = sounds.mapNotNull { it.rights?.id }.distinct(),
)
