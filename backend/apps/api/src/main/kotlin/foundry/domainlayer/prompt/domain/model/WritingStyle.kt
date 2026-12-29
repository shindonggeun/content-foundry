package foundry.domainlayer.prompt.domain.model

import java.time.Instant
import java.util.UUID

/** 운영자가 정하는 말투. 템플릿의 채널 변수로만 쓴다. */
data class WritingStyleValues(val tone: String, val audience: String, val avoid: List<String>)

class WritingStyle(val channelId: UUID, val version: Int, val values: WritingStyleValues, val updatedAt: Instant)
