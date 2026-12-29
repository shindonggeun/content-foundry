package foundry.domainlayer.auth.domain.model

import java.util.UUID

/** 요청을 보낸 사용자. 요청마다 DB 에서 다시 읽으므로 권한을 회수하면 다음 요청부터 막힌다. */
data class Actor(val userId: UUID, val loginId: String, val admin: Boolean)
