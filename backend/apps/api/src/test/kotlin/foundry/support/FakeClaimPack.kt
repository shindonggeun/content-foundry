package foundry.support

import foundry.domainlayer.discovery.application.service.ResearchRevisions
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.hash.sha256Hex
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.getBean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** #78. 조사 이력이 없는 시험용 소재에 합성 원문과 첫 조사 회차를 함께 저장한다. 검토와 승인은 만들지 않는다. */
class FakeClaimPack(beans: BeanFactory) {
    private val jdbc = beans.getBean<JdbcClient>()
    private val revisions = beans.getBean<ResearchRevisions>()
    private val transactions = beans.getBean<TransactionTemplate>()

    fun seed(channelId: UUID, topicId: UUID): ClaimPack = checkNotNull(transactions.execute {
        val topic = requireNotNull(revisions.lock(channelId, topicId)) { "이 채널의 소재가 아닙니다" }
        val latest = revisions.latest(topic)
        check(latest.pack == null) { "이미 조사한 소재입니다" }

        val count = "첫날 기록한 별똥별은 모두 12개였다."
        val duration = "관측은 오후 9시부터 10시까지 진행됐다."
        val weather = "관측 시간 동안 하늘에 구름이 없었다."
        val log = page(channelId, topicId, "log", "가상 별빛 관측소의 관측 일지\n$duration\n$count")
        val sky = page(channelId, topicId, "sky", "가상 별빛 관측소의 기상 기록\n$weather")
        val claims = listOf(
            Claim(
                subject("관측팀이 별똥별 12개를 기록했다."),
                listOf(log.cite(count), sky.cite(weather, EvidenceRelation.CONTEXT)),
            ),
            Claim(subject("관측팀은 한 시간 동안 관측했다."), listOf(log.cite(duration))),
        )
        revisions.append(latest, claims)
    })

    private fun subject(statement: String) =
        ClaimSubject(UUID.randomUUID(), 1, statement, "가상 별빛 관측소 첫날", ClaimType.FACT)

    private class Page(val id: UUID, val url: WebUrl) {
        fun cite(quote: String, relation: EvidenceRelation = EvidenceRelation.SUPPORTS) =
            ClaimEvidence(id, quote, relation, url.value)
    }

    /** 읽기 요청이나 대화 기록 없이 원문 버전만 심는다. FAKE 원문은 실제 검증 근거로 인정되지 않는다. */
    private fun page(channelId: UUID, topicId: UUID, name: String, body: String): Page {
        val url = checkNotNull(WebUrl.parse("https://observatory.example.test/$topicId/$name"))
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO web_page_versions
                (id, channel_id, url, url_hash, version_no, content_hash, provider, media_type, body, truncated)
            VALUES (?, ?, ?, ?, 1, ?, 'FAKE', 'text/plain', ?, false)
            """,
        ).params(id, channelId, url.value, url.hash, sha256Hex(body.toByteArray()), body).update()
        return Page(id, url)
    }
}
