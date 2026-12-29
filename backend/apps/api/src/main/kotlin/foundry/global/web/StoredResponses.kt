package foundry.global.web

import foundry.global.idempotency.StoredResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity

/** 첫 응답과 재요청의 응답을 같은 방법으로 만든다. */
fun StoredResponse.toResponseEntity(): ResponseEntity<String> = ResponseEntity.status(status)
    .contentType(MediaType.APPLICATION_JSON)
    .headers { headers -> location?.let { headers[HttpHeaders.LOCATION] = it } }
    .body(body)
