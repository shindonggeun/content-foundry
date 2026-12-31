package foundry.domainlayer.speech.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.speech.application.service.PronunciationDictionaryService
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.PronunciationDictionaryVersion
import foundry.domainlayer.speech.domain.model.PronunciationEntry
import foundry.domainlayer.speech.domain.model.pronunciationProblem
import foundry.global.validation.requiredArrayProblem
import foundry.global.web.CheckedTextField
import foundry.global.web.ErrorDetail
import foundry.global.web.expectedVersion
import foundry.global.web.parseUuid
import foundry.global.web.problems
import foundry.global.web.readJsonObject
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

private const val PATH = "/api/v1/channels/{channelId}/pronunciation-dictionary"
private const val ENTRIES = "entries"

/** DB 의 `pronunciation_dictionaries_entries`(V32) 와 같다. */
private const val MAX_ENTRIES = 500

/** 틀린 곳이 많으면 앞에서부터 이만큼만 답한다. */
private const val MAX_PROBLEMS = 100
private val WRITTEN = CheckedTextField("written", ::pronunciationProblem)
private val SPOKEN = CheckedTextField("spoken", ::pronunciationProblem)
private val CHECKS: Map<String, (JsonNode?) -> String?> = mapOf(ENTRIES to ::entriesProblem)
private val ENTRY_CHECKS: Map<String, (JsonNode?) -> String?> =
    mapOf(WRITTEN.name to WRITTEN::problem, SPOKEN.name to SPOKEN::problem)

/** 저장한 적이 없으면 [version] 이 0, [updatedAt] 이 null 이고 [entries] 가 비어 있다. */
class PronunciationDictionaryResponse(
    val channelId: UUID,
    val version: Int,
    val updatedAt: Instant?,
    val entries: List<PronunciationEntryBody>,
)

/** 요청 항목과 같은 모양이다. */
class PronunciationEntryBody(val written: String, val spoken: String)

@RestController
@Profile("api")
class PronunciationDictionaryController(private val dictionaries: PronunciationDictionaryService) {
    @GetMapping(PATH)
    fun get(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
    ): ResponseEntity<PronunciationDictionaryResponse> {
        val channel = parseUuid("channelId", channelId)
        return dictionaries.get(session.actor, channel).toResponse(channel)
    }

    @PutMapping(PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun update(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<PronunciationDictionaryResponse> {
        val channel = parseUuid("channelId", channelId)
        return dictionaries.save(
            session.actor,
            channel,
            request.expectedVersion(minimum = 0),
            request.readJsonObject(::dictionaryProblems).toDictionary(),
            request.traceId,
        ).toResponse(channel)
    }

    private fun PronunciationDictionaryVersion?.toResponse(channelId: UUID): ResponseEntity<PronunciationDictionaryResponse> {
        val version = this?.version ?: 0
        val entries = this?.entries.orEmpty().map { PronunciationEntryBody(it.written, it.spoken) }
        return ResponseEntity.ok().eTag("\"$version\"")
            .body(PronunciationDictionaryResponse(channelId, version, this?.updatedAt, entries))
    }
}

private fun dictionaryProblems(root: JsonNode): List<ErrorDetail> {
    val shape = root.problems(CHECKS)
    if (entriesProblem(root[ENTRIES]) != null) return shape
    val seen = mutableSetOf<String>()
    return (shape + root[ENTRIES].values().flatMapIndexed { index, entry -> entry.entryProblems("/$ENTRIES/$index", seen) })
        .take(MAX_PROBLEMS)
}

private fun entriesProblem(value: JsonNode?): String? =
    requiredArrayProblem(value) { if (it > MAX_ENTRIES) "${MAX_ENTRIES}개까지 저장합니다" else null }

/** [seen] 은 앞의 항목들의 표기다. 표기가 겹치면 어느 읽기가 맞는지 알 수 없다. */
private fun JsonNode.entryProblems(at: String, seen: MutableSet<String>): List<ErrorDetail> {
    if (!isObject) return listOf(ErrorDetail(at, "객체여야 합니다"))
    val written = this[WRITTEN.name]
    val repeated = WRITTEN.problem(written) == null && !seen.add(written.stringValue())
    return problems(ENTRY_CHECKS, at) +
        listOfNotNull(ErrorDetail("$at/${WRITTEN.name}", "앞의 항목과 표기가 같습니다").takeIf { repeated })
}

/** [dictionaryProblems] 를 통과한 본문만 넘긴다. */
private fun JsonNode.toDictionary() = PronunciationDictionary.of(
    this[ENTRIES].values().map { PronunciationEntry(it[WRITTEN.name].stringValue(), it[SPOKEN.name].stringValue()) },
)
