package foundry.domainlayer.content.domain.model

import foundry.global.hash.stableHash
import java.util.UUID

/** V34 도 같은 값으로 막는다. `entry_count` 상한은 문구 121개(제목과 장면 60개의 내레이션, 자막)에 이 값을 곱한 수다. */
private const val MAX_CLAIMS_PER_PHRASE = 10

/** 주장을 잇는 문구의 종류. 선언한 순서가 저장과 해시의 순서라 바꾸지 않는다. */
enum class ClaimTarget { TITLE, NARRATION, CAPTION }

/** 문구의 자리. [sceneSeq] 는 제목이면 null 이다. */
data class ClaimPlace(val target: ClaimTarget, val sceneSeq: Int? = null)

/** 사람이 문구에 남긴 표시. 주장에 잇거나([ClaimRef]) 사실 주장이 아니라고 적는다([NoClaimReason]). */
sealed interface ClaimMark

/** 조사 회차에 있는 주장. content 는 discovery 를 참조하지 않아 값으로 받는다. */
data class ClaimRef(val claimId: UUID, val version: Int) : ClaimMark

/** 의견, 질문, 가정, 비유, 연출(인사나 전환). 자유 글은 받지 않는다. */
enum class NoClaimReason : ClaimMark { OPINION, QUESTION, ASSUMPTION, ANALOGY, DIRECTION }

data class ClaimEntry(val place: ClaimPlace, val mark: ClaimMark)

/**
 * revision 하나의 연결 전체. 봉인한 조사 회차 하나를 고정하고, 적지 않은 문구는 미연결이다.
 *
 * [entries] 는 받은 순서와 관계없이 장면 자리, 종류, 주장 ID 의 글자 순이다. 저장하는 `entry_no` 와 해시의 순서도 같다.
 */
class ClaimLinks(val topicId: UUID, val researchRevision: Int, entries: List<ClaimEntry>) {
    val entries: List<ClaimEntry> = entries.sortedWith(
        compareBy({ it.place.sceneSeq ?: 0 }, { it.place.target }, { (it.mark as? ClaimRef)?.claimId.toString() }),
    )
}

/** 사람이 저장했거나([LINKED]) 새 revision 을 저장할 때 앞 revision 에서 이어진([CARRIED]) 묶음. */
enum class ClaimSetOrigin { LINKED, CARRIED }

/** 저장한 연결 묶음. 바뀌지 않고 새 묶음만 쌓이며, [setNo] 가 가장 큰 것이 그 revision 의 지금 연결이다. */
class ClaimSet(val setNo: Int, val origin: ClaimSetOrigin, val links: ClaimLinks)

/** 묶음의 번호, 저장된 [claimLinksHash] 와 고정한 조사 회차. 연결을 읽지 않고 같은 묶음인지, 어느 근거 승인을 볼지 안다. */
data class ClaimSetDigest(val setNo: Int, val linksHash: String, val topicId: UUID, val researchRevision: Int)

/**
 * 연결 해시 `claim-links-v1`. 규칙을 바꾸면 저장된 해시와 어긋나므로 접두어를 올린다.
 *
 * revision, 묶음 번호, 이어진 것인지는 넣지 않아 같은 연결이면 값이 같다. 제목에는 장면 자리를 이름째 뺀다.
 */
fun claimLinksHash(links: ClaimLinks): String {
    val parts = buildList {
        add("claim-links-v1")
        addAll(listOf("topicId", "${links.topicId}", "researchRevision", "${links.researchRevision}"))
        addAll(listOf("entries", "${links.entries.size}"))
        links.entries.forEach { (place, mark) ->
            addAll(listOf("target", place.target.name))
            place.sceneSeq?.let { addAll(listOf("sceneSeq", "$it")) }
            when (mark) {
                is ClaimRef -> addAll(listOf("claimId", "${mark.claimId}", "claimVersion", "${mark.version}"))
                is NoClaimReason -> addAll(listOf("noClaim", mark.name))
            }
        }
    }
    return stableHash(*parts.toTypedArray())
}

/**
 * 장면이 [sceneCount] 개인 revision 에 저장할 수 없는 이유. 이름은 `entries/3` 처럼 받은 목록의 위치다. 문제가 없으면
 * 비어 있다. 주장이 그 조사 회차에 있는지는 여기서 알 수 없어 discovery 의 유스케이스가 함께 본다.
 */
fun List<ClaimEntry>.problems(sceneCount: Int): Map<String, String> {
    val places = claimPlaces(sceneCount).toSet()
    val seen = mutableMapOf<ClaimPlace, MutableList<ClaimMark>>()
    return buildMap {
        forEachIndexed { index, (place, mark) ->
            val earlier = seen.getOrPut(place) { mutableListOf() }
            val reason = when {
                place !in places -> "이 대본에 없는 문구입니다"
                earlier.isNotEmpty() && (mark is NoClaimReason || earlier.any { it is NoClaimReason }) ->
                    "주장이 없다고 적은 문구에는 다른 표시를 함께 둘 수 없습니다"
                mark is ClaimRef && earlier.any { it is ClaimRef && it.claimId == mark.claimId } ->
                    "같은 문구에 같은 주장을 두 번 이었습니다"
                earlier.size >= MAX_CLAIMS_PER_PHRASE -> "한 문구에는 주장을 ${MAX_CLAIMS_PER_PHRASE}개까지 이을 수 있습니다"
                else -> null
            }
            reason?.let { put("entries/$index", it) }
            earlier += mark
        }
    }
}

/**
 * [before] 에 붙인 [links] 가운데 [after] 에서도 글자가 그대로인 문구의 것만 옮긴다. 조사 회차는 바꾸지 않는다.
 *
 * 같은 종류의 문구끼리만 본다. 앞에서 글자가 같은 문구들의 표시가 모두 같으면 어느 것이든 결과가 같으므로 그 표시를 옮긴다.
 * 표시가 다르면 어느 문구인지 자리만으로는 알 수 없다. 장면을 지우거나 끼워 넣거나 맞바꾸면 다른 문구가 그 자리에 오기 때문이다.
 * 그 글자가 있는 자리가 모두 그대로이고 장면의 다른 문구도 그대로일 때만 제자리의 표시를 옮기고, 아니면 미연결로 둔다.
 */
fun carryClaims(links: ClaimLinks, before: RevisionDraft, after: RevisionDraft): ClaimLinks {
    val old = before.phrases()
    val new = after.phrases()
    val marks = links.entries.groupBy({ it.place }, { it.mark })
    val carried = new.flatMap { (place, text) ->
        val same = old.placesOf(place.target, text)
        val stayed = same == new.placesOf(place.target, text) && old.inScene(place) == new.inScene(place)
        val from = if (same.distinctBy { marks[it].orEmpty().toSet() }.size == 1) same.first() else place.takeIf { stayed }
        marks[from].orEmpty().map { ClaimEntry(place, it) }
    }
    return ClaimLinks(links.topicId, links.researchRevision, carried)
}

private fun Map<ClaimPlace, String>.placesOf(target: ClaimTarget, text: String): Set<ClaimPlace> =
    filter { (place, words) -> place.target == target && words == text }.keys

private fun Map<ClaimPlace, String>.inScene(place: ClaimPlace): List<String> =
    filterKeys { it.sceneSeq == place.sceneSeq }.values.toList()

/** 주장을 이을 수 있는 자리 전부. 제목 다음에 장면마다 내레이션, 자막이 온다. */
fun claimPlaces(sceneCount: Int): List<ClaimPlace> = listOf(ClaimPlace(ClaimTarget.TITLE)) +
    (1..sceneCount).flatMap { listOf(ClaimPlace(ClaimTarget.NARRATION, it), ClaimPlace(ClaimTarget.CAPTION, it)) }

private fun RevisionDraft.phrases(): Map<ClaimPlace, String> = claimPlaces(scenes.size)
    .zip(listOf(title) + scenes.flatMap { listOf(it.narration, it.caption) }).toMap()
