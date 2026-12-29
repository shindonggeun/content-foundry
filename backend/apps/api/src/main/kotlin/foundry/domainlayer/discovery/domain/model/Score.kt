package foundry.domainlayer.discovery.domain.model

const val MAX_RATING = 5

private const val VERSION = "score-v1"

/** 점수의 항목과 만점. 만점은 [MAX_RATING] 으로 나누어떨어져야 사람이 매긴 점수가 정수로 남는다. */
enum class ScoreItem(val maximum: Int) {
    INTEREST(25), GENERAL_RELEVANCE(25), EDUCATIONAL_VALUE(15), VISUAL_POTENTIAL(15), EVIDENCE_ACCESS(20),
}

/** [points] 가 null 이면 확인하지 못했다. 0점과 다르다. */
class ScoreComponent(val points: Int?, val reason: String)

class Score(val version: String, val components: Map<ScoreItem, ScoreComponent>) {
    val points = components.values.sumOf { it.points ?: 0 }

    /** 확인한 항목의 만점의 합. */
    val knownMaximum = components.filterValues { it.points != null }.keys.sumOf { it.maximum }
}

/** [ratings] 는 사람이 항목마다 가장 나중에 매긴 0~5점, [feedCount] 는 질문이 나온 서로 다른 등록 출처의 수다. */
class ScoreEvidence(val ratings: Map<ScoreItem, Int> = emptyMap(), val feedCount: Int = 0)

/** 관심만 자동으로 매긴다. 근거 접근성은 링크가 있어도 매기지 않는다. 링크가 있다는 것은 근거가 아니다. */
internal fun score(evidence: ScoreEvidence) = Score(
    VERSION,
    ScoreItem.entries.associateWith { item ->
        val rating = evidence.ratings[item]
        val feedCount = evidence.feedCount
        when {
            rating != null -> ScoreComponent(rating * item.maximum / MAX_RATING, "사람이 매긴 점수입니다")
            item != ScoreItem.INTEREST || feedCount == 0 -> ScoreComponent(null, "아직 확인하지 않았습니다")
            feedCount == 1 -> ScoreComponent(10, "등록한 출처 한 곳에서 나왔습니다")
            feedCount == 2 -> ScoreComponent(20, "등록한 출처 두 곳에서 나왔습니다")
            else -> ScoreComponent(25, "등록한 출처 세 곳 이상에서 나왔습니다")
        }
    },
)
