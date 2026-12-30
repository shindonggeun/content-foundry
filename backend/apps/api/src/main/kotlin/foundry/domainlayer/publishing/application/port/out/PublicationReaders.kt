package foundry.domainlayer.publishing.application.port.out

import foundry.domainlayer.publishing.domain.model.RecentTitle
import foundry.domainlayer.publishing.domain.model.ScriptFacts
import foundry.domainlayer.publishing.domain.model.ScriptScope
import java.util.UUID

/** 해당 대본에 실제로 쓰였고 검수까지 끝난 주장만 반환한다. 연결이 확정되지 않았으면 null. */
fun interface ScriptFactsReader {
    fun find(scope: ScriptScope): ScriptFacts?
}

/** 채널에 속한 최근 영상의 제목을 로컬 기록에서 읽는다. */
fun interface RecentTitleReader {
    fun find(channelId: UUID): List<RecentTitle>
}
