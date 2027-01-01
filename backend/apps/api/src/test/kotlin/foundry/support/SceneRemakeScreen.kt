package foundry.support

import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.SceneStep
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.getBean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.util.UUID

/**
 * 앱이 장면을 만드는 콘텐츠를 1차 확인에서 접수하고 완성본의 장면을 다시 만들게 하는 화면. [reviewed] 는 앱이 만든 음성을 쓰고, 영상을 연결하지
 * 않은 장면이 있다. worker 가 없으므로 결과는 [finish] 가 행으로 넣는다. 장면은 0부터 센다.
 */
class SceneRemakeScreen(
    beans: BeanFactory, private val port: Int, private val reviewed: ReviewedProduction, private val session: TestSession,
) {
    private val jdbc = beans.getBean<JdbcClient>()
    private val productions = beans.getBean<Productions>()
    private val path = "/api/v1/contents/${reviewed.content}"

    fun review(): JsonNode = request(port, "GET", "$path/first-review", *session.headers).json("FirstReview")

    /** 1차 확인을 보고 바로 접수한다. */
    fun accept(): Production = request(
        port, "POST", "$path/first-approvals", *session.headers, "Idempotency-Key", randomKey(),
        body = Contracts.json.writeValueAsString(review().toFirstApproval()),
    ).accepted()

    /** [seen] 의 완성본을 보고 [scene] 을 골라 보낸다. */
    fun send(
        scene: Int, seen: Production, key: String = randomKey(), session: TestSession = this.session, port: Int = this.port,
    ): HttpResponse<String> = send(mapOf("productionId" to seen.id, "sceneId" to reviewed.scenes[scene]), key, session, port)

    fun send(
        body: Map<String, Any?>, key: String = randomKey(), session: TestSession = this.session, port: Int = this.port,
        content: UUID = reviewed.content,
    ): HttpResponse<String> = request(
        port, "POST", "/api/v1/contents/$content/scene-remakes", *session.headers, "Idempotency-Key", key,
        body = Contracts.json.writeValueAsString(body),
    )

    /** 새 제작. */
    fun remake(scene: Int, seen: Production): Production = send(scene, seen).accepted()

    /** 접수한 답의 제작. */
    private fun HttpResponse<String>.accepted(): Production =
        checkNotNull(productions.find(reviewed.channel, UUID.fromString(json("AcceptedProduction", 202)["productionId"].asString())))

    /**
     * worker 가 끝낸 것처럼, 아직 영상이 없는 장면의 결과와 완성본을 넣고 확인을 기다리게 한다. 완성본에 든 장면 영상의 파일을 장면 순서로
     * 돌려준다. [voices] 는 함께 든 음성이다.
     */
    fun finish(production: Production, voices: List<UUID> = emptyList()): List<UUID> {
        val linked = jdbc.sql("SELECT scene_id, asset_id FROM scene_videos WHERE scene_id IN (:scenes)").param("scenes", reviewed.scenes)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }.list().toMap()
        for (scene in reviewed.scenes - linked.keys - productions.findGeneratedVideos(production).keys) {
            SceneStep.entries.forEach { reviewed.generate(production, scene, step = it) }
        }
        val videos = productions.findGeneratedVideos(production) + linked
        val shown = reviewed.scenes.map(videos::getValue)
        jdbc.sql("UPDATE jobs SET status = 'SUCCEEDED' WHERE channel_id = ? AND input ->> 'productionId' = ? AND status <> 'CANCELLED'")
            .params(reviewed.channel, "${production.id}").update()
        jdbc.addRender(reviewed, production, mock = true, renderRecord(shown + voices))
        jdbc.setContentState(reviewed.content, ContentState.REVIEW_REQUIRED)
        return shown
    }
}

/** 확정한 파일의 행을 앱이 만들 수 없는 값([set])으로 바꾼다. DB 가 바꾸지 못하게 지키므로 트리거를 끈 트랜잭션에서 쓴다. */
fun TransactionTemplate.rewriteAssets(jdbc: JdbcClient, assets: Collection<UUID>, set: String) = executeWithoutResult {
    jdbc.sql("SET LOCAL session_replication_role = replica").update()
    val changed = jdbc.sql("UPDATE assets SET $set WHERE id IN (:assets)").param("assets", assets).update()
    check(changed == assets.size) { "파일이 없습니다: $assets" }
}
