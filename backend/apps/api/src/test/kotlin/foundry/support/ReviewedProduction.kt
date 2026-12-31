package foundry.support

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.application.service.EvidenceDecisions
import foundry.domainlayer.content.application.service.FirstReviewDecisions
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.FirstReviewSubject
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.application.service.EvidenceApprovals
import foundry.domainlayer.discovery.application.service.NewEvidenceDecision
import foundry.domainlayer.discovery.application.service.SealedResearchReader
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.job.application.service.JobIntake
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.production.application.port.out.ProductionStore
import foundry.domainlayer.production.application.port.out.SceneAssetStore
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionApprovals
import foundry.domainlayer.production.domain.model.ProductionReview
import foundry.domainlayer.production.domain.model.ProductionStop
import foundry.domainlayer.production.domain.model.SCENE_HEIGHT
import foundry.domainlayer.production.domain.model.SCENE_WIDTH
import foundry.domainlayer.production.domain.model.SceneAssetJob
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.global.hash.sha256Hex
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.getBean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * 1차 확인을 받을 수 있는 콘텐츠 하나. 근거와 대본을 승인했고 장면마다 목소리를 확인한 영상을 연결했다. 앱이 음성을 만드는 채널이면
 * [voiceChecked] 를 false 로 준다.
 * API 가 없는 역할에서도 쓰게 유스케이스를 직접 부르고, 영상의 연결과 목소리 확인은 SQL 로 적는다. [actor] 는 채널의 OWNER 다.
 */
class ReviewedProduction(
    beans: BeanFactory, private val actor: Actor, val channel: UUID,
    draft: RevisionDraft = sampleDraft.copy(title = "제목 ${UUID.randomUUID()}"), voiceChecked: Boolean = true,
) {
    private val jdbc = beans.getBean<JdbcClient>()
    private val productions = beans.getBean<Productions>()
    private val contents = beans.getBean<ContentService>()
    private val settings = beans.getBean<ProductionSettingsService>()
    private val store = beans.getBean<ProductionStore>()
    private val decisions = beans.getBean<FirstReviewDecisions>()
    private val evidence = beans.getBean<EvidenceApprovals>()
    private val evidenceDecisions = beans.getBean<EvidenceDecisions>()
    private val packs = beans.getBean<ClaimPackWriter>()
    private val sealed = beans.getBean<SealedResearchReader>()
    private val transactions = beans.getBean<TransactionTemplate>()
    private val sceneAssets = beans.getBean<SceneAssetStore>()

    /** API 가 없는 역할에는 없다. */
    private val jobs by lazy { beans.getBean<JobIntake>() }

    val script = ReviewedScript(beans, actor, channel)
    val topic = script.topic
    val content = script.content
    val revision = script.edit(draft)
    val scriptApproval = script.decide(revision)

    /** 장면 순서다. */
    val scenes: List<UUID> = jdbc.sql("SELECT id FROM scenes WHERE revision_id = ? ORDER BY seq").param(revision.id)
        .query(UUID::class.java).list().filterNotNull()
    val clips: List<UUID> = scenes.map { link(it, voiceChecked) }

    init {
        research(1)
        decideEvidence()
    }

    /** 의견 하나를 담아 봉인한 조사 회차. 사실이 아닌 주장만 있어 근거 없이도 승인할 수 있다. */
    fun research(researchRevision: Int, topic: UUID = this.topic): Unit = packs.save(
        ClaimPack(
            ResearchRevision(channel, topic, researchRevision),
            listOf(Claim(ClaimSubject(UUID.randomUUID(), 1, "수리선은 멋지다.", "범위", ClaimType.OPINION), emptyList())),
        ),
        emptyList(),
    )

    /** 회차를 본 대로 결정하고 ID 를 돌려준다. */
    fun decideEvidence(decision: ApprovalDecision = ApprovalDecision.APPROVE, researchRevision: Int = 1): UUID {
        val hash = checkNotNull(sealed.find(ResearchRevision(channel, topic, researchRevision))).subjectHash
        val last = evidenceDecisions.findLatest(channel, topic)?.id
        val request = IdempotentRequest("approveEvidence", randomKey(), stableHash("test"))
        val response = evidence.decide(actor, topic, NewEvidenceDecision(decision, researchRevision, hash, last), request, "trace") {
            StoredResponse(201, "${it.id}")
        }
        return UUID.fromString(response.body)
    }

    /** 장면의 영상을 새 파일로 바꾸고 그 파일의 ID 를 돌려준다. 행만 넣는다. 저장소가 필요하면 [CLIP] 을 그 자리에 둔다. */
    fun link(scene: UUID, voiceChecked: Boolean = true): UUID {
        val asset = UUID.randomUUID().also { addVideo(it, 8000, "MANUAL_IMPORT", "REVIEW_REQUIRED") }
        jdbc.sql(
            """
            INSERT INTO scene_videos (scene_id, channel_id, asset_id, tool, visible_watermark, width, height, duration_ms,
                                      audio_asset_id, voice_checked_asset_id)
            VALUES (:scene, :channel, :asset, 'MUSE', false, 720, 1280, 8000, :asset, :voiceChecked)
            ON CONFLICT (scene_id) DO UPDATE SET asset_id = EXCLUDED.asset_id, audio_asset_id = EXCLUDED.audio_asset_id,
                                                 voice_checked_asset_id = EXCLUDED.voice_checked_asset_id
            """,
        ).param("scene", scene).param("channel", channel).param("asset", asset)
            .param("voiceChecked", asset.takeIf { voiceChecked }).update()
        return asset
    }

    /** 장면의 영상 연결을 푼다. */
    fun unlink(scene: UUID) {
        jdbc.sql("DELETE FROM scene_videos WHERE scene_id = ?").param(scene).update()
    }

    /**
     * [production] 의 장면 영상이나 그림을 앱이 만든 것처럼 적고 파일의 ID 를 돌려준다. [link] 처럼 행만 넣는다. 접수한 첫 작업이 있으면
     * 그 작업의 결과이고 작업의 상태는 바꾸지 않는다.
     */
    fun generate(production: Production, scene: UUID, durationMs: Int = 8000, step: SceneStep = SceneStep.VIDEO): UUID {
        val job = SceneAssetJob(production.id, scene, step, round = 1, accountId = UUID.randomUUID(), sceneMs = durationMs)
        val subject = JobRevision(content, revision.id, revision.revisionNo, production.approvals.script)
        transactions.executeWithoutResult {
            jobs.find(channel, job.id)
                ?: jobs.enqueue(actor.userId, NewJob(job.id, channel, JobType.SCENE_ASSET, job.toInput(), "trace", subject))
            if (step == SceneStep.VIDEO) addVideo(job.assetId, durationMs, "MOCK", "NOT_PUBLISHABLE") else addImage(job.assetId)
            sceneAssets.insert(production, job, SCENE_WIDTH, SCENE_HEIGHT)
        }
        return job.assetId
    }

    private fun addImage(asset: UUID) {
        jdbc.sql(
            """
            INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, source_mode, rights_status, status,
                                ready_at, expires_at)
            VALUES (:id, :channel, 'IMAGE', 'image/png', 'channels/' || :channel || '/assets/' || :id || '/original.png',
                    :sha256, 1, 'MOCK', 'NOT_PUBLISHABLE', 'READY', now(), now() + interval '1 day')
            """,
        ).param("id", asset).param("channel", channel).param("sha256", sha256Hex(CLIP)).update()
    }

    private fun addVideo(asset: UUID, durationMs: Int, source: String, rights: String) {
        jdbc.sql(
            """
            INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                                rights_status, status, ready_at, expires_at)
            VALUES (:id, :channel, 'VIDEO', 'video/mp4', 'channels/' || :channel || '/assets/' || :id || '/original.mp4',
                    :sha256, :size, :durationMs, :source, :rights, 'READY', now(), now() + interval '1 day')
            """,
        ).param("id", asset).param("channel", channel).param("sha256", sha256Hex(CLIP)).param("size", CLIP.size)
            .param("durationMs", durationMs).param("source", source).param("rights", rights).update()
    }

    /** 지금 확인할 것. [from] 은 다른 채널로 읽어 볼 때만 준다. */
    fun review(from: UUID = channel): ProductionReview = productions.review(
        from, content, checkNotNull(contents.get(actor, content).currentRevision), settings.get(actor, channel),
    )

    /** 주제나 제작을 지금 본 대로 결정하고 ID 를 돌려준다. */
    fun decide(subject: FirstReviewSubject, decision: ApprovalDecision = ApprovalDecision.APPROVE): UUID =
        checkNotNull(
            transactions.execute {
                productions.lock(channel, content)
                append(subject, decision, review())
            },
        )

    /** 제작을 새로 승인하고 넣는다. 주제는 유효한 승인이 없을 때만 새로 승인한다. */
    fun start(): Production = checkNotNull(
        transactions.execute {
            productions.lock(channel, content)
            val review = review()
            store.append(
                channel, content, review.targets.script.id,
                ProductionApprovals(
                    topic = review.topicApprovalId ?: append(FirstReviewSubject.TOPIC, ApprovalDecision.APPROVE, review),
                    evidence = review.evidenceApprovalId,
                    script = checkNotNull(review.scriptApprovalId),
                    production = append(FirstReviewSubject.PRODUCTION, ApprovalDecision.APPROVE, review),
                ),
            )
        },
    )

    fun findStop(production: Production): ProductionStop? = transactions.execute { productions.findStop(production) }

    private fun append(subject: FirstReviewSubject, decision: ApprovalDecision, review: ProductionReview): UUID {
        val target = when (subject) {
            FirstReviewSubject.TOPIC -> review.targets.topic
            FirstReviewSubject.PRODUCTION -> review.targets.production
        }
        return decisions.append(
            channel, subject, target.id, target.version, target.hash, decision, notes = null, actor.userId, "trace",
        ).id
    }

    companion object {
        /** 연결하거나 만든 모든 영상의 내용. */
        val CLIP = "\u0000\u0000\u0000\u0018ftypisom장면 영상".toByteArray()
    }
}

/** 1차 확인의 조회가 준 값으로 만든 접수의 본문. 화면이 보여 준 값을 그대로 보낸다. */
fun JsonNode.toFirstApproval(): Map<String, Any> = mapOf(
    "topicHash" to this["topic"]["subjectHash"].asString(),
    "researchRevision" to this["evidence"]["subjectVersion"].asInt(),
    "evidenceHash" to this["evidence"]["subjectHash"].asString(),
    "revisionNo" to this["script"]["subjectVersion"].asInt(),
    "scriptHash" to this["script"]["subjectHash"].asString(),
    "productionHash" to this["production"]["subjectHash"].asString(),
    "productionSettingsVersion" to this["productionSettingsVersion"].asInt(),
)
