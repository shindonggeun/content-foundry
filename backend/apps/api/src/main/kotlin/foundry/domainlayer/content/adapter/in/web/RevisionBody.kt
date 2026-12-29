package foundry.domainlayer.content.adapter.`in`.web

import foundry.domainlayer.content.application.service.readRevisionDraft
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.global.web.ErrorDetail
import foundry.global.web.InvalidRequestException
import foundry.global.web.parseJsonObject

/** 제목과 장면 전체를 읽는다. 본문에서 JSON 객체를 읽는 규칙만 다른 요청과 같고, 안의 모양은 [readRevisionDraft] 가 본다. */
internal fun parseRevisionDraft(body: ByteArray): RevisionDraft {
    val reading = readRevisionDraft(parseJsonObject(body) { emptyList() })
    return reading.value
        ?: throw InvalidRequestException(reading.problems.map { (path, reason) -> ErrorDetail(path, reason) })
}
