package foundry.domainlayer.production.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.production.domain.model.Production
import foundry.global.hash.stableHash
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.count
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * P3-48: V40 의 장면 결과와 다시 만든 기록, P3-64: V47 의 다시 쓰는 영상. 앱이 만들지 않는 행도 DB 가 거절하는지 SQL 로 확인한다.
 */
@PostgresApiTest
class SceneAssetTablesPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
    passwords: PasswordHasher,
) {
    private val owner = jdbc.addUser(passwords)
    private val mine = Accepted(newChannel())

    /** 접수한 제작 하나와 그 장면의 행. */
    private inner class Accepted(val channel: UUID) {
        val reviewed = ReviewedProduction(beans, Actor(owner.id, owner.loginId, admin = false), channel)
        val production: Production = reviewed.start()
        val scene: UUID = reviewed.scenes[0]

        fun job(step: String, vararg changes: Pair<String, Any?>, scene: UUID = this.scene, production: UUID = this.production.id): UUID {
            val id = UUID.randomUUID()
            val row = mapOf(
                "id" to id, "channel_id" to channel, "subject_type" to "REVISION", "subject_id" to reviewed.revision.id,
                "subject_version" to 1, "revision_id" to reviewed.revision.id, "script_approval_id" to reviewed.scriptApproval,
                "type" to "SCENE_ASSET", "parameter_hash" to stableHash("$id"), "status" to "READY", "trace_id" to "trace",
                "input" to """{"productionId":"$production","sceneId":"$scene","step":"$step"}""",
            )
            insert("jobs", row + changes)
            return id
        }

        fun asset(image: Boolean, vararg changes: Pair<String, Any?>): UUID {
            val id = UUID.randomUUID()
            val now = OffsetDateTime.now()
            val row = mapOf(
                "id" to id, "channel_id" to channel, "kind" to if (image) "IMAGE" else "VIDEO",
                "media_type" to if (image) "image/png" else "video/mp4",
                "object_key" to "channels/$channel/assets/$id/original.${if (image) "png" else "mp4"}", "sha256" to "a".repeat(64),
                "size_bytes" to 1L, "duration_ms" to if (image) null else 15_000, "source_mode" to "MOCK",
                "rights_status" to "NOT_PUBLISHABLE", "status" to "READY", "ready_at" to now, "expires_at" to now.plusDays(1),
            )
            insert("assets", row + changes)
            return id
        }

        fun row(step: String, production: UUID = this.production.id, scene: UUID = this.scene): Map<String, Any?> = mapOf(
            "id" to UUID.randomUUID(), "channel_id" to channel, "production_id" to production, "scene_id" to scene, "step" to step,
            "job_id" to job(step, scene = scene, production = production), "asset_id" to asset(step == "IMAGE"), "width" to 720,
            "height" to 1280,
        )

        /** 결과를 넣고 그 행의 ID 를 돌려준다. */
        fun make(step: String = "VIDEO", production: UUID = this.production.id, scene: UUID = this.scene): UUID =
            row(step, production, scene).let { insert("scene_assets", it); it["id"] as UUID }

        /** [production] 이 [made] 를 다시 쓴다는 행. */
        fun reuse(production: UUID, made: UUID): Map<String, Any?> =
            mapOf("production_id" to production, "scene_id" to scene, "channel_id" to channel, "scene_asset_id" to made)

        fun regeneration(): Map<String, Any?> =
            mapOf("production_id" to production.id, "scene_id" to scene, "channel_id" to channel, "job_id" to job("IMAGE"))
    }

    @Test
    fun `a scene has one result for each step made by its own job`() {
        val row = mine.row("IMAGE")
        val other = Accepted(newChannel())
        val sibling = Accepted(mine.channel)
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("scene_assets_$constraint") { insert("scene_assets", row + changes) }

        refused("follow_production", "job_id" to mine.job("IMAGE", "type" to "RENDER_FINAL"))
        refused("follow_production", "job_id" to mine.job("VIDEO"))
        refused("follow_production", "job_id" to mine.job("IMAGE", scene = mine.reviewed.scenes[1]))
        refused("follow_production", "job_id" to mine.job("IMAGE", production = sibling.production.id))
        refused("follow_production", "job_id" to mine.job("IMAGE", "input" to "{}"))
        refused("follow_production", "job_id" to sibling.job("IMAGE", scene = mine.scene, production = mine.production.id))
        refused("follow_production", "job_id" to other.job("IMAGE", scene = mine.scene, production = mine.production.id))
        refused("follow_production", "production_id" to sibling.production.id)
        refused("follow_production", "channel_id" to other.channel)
        // 다른 대본의 장면. 작업의 입력까지 맞춰도 거절한다
        refused("follow_production", "scene_id" to sibling.scene, "job_id" to mine.job("IMAGE", scene = sibling.scene))
        // 같은 revision 을 다시 승인한 뒤의 작업
        val again = mine.reviewed.run { script.decide(revision) }
        refused("follow_production", "job_id" to mine.job("IMAGE", "script_approval_id" to again))

        refused("asset_is_generated", "asset_id" to mine.asset(image = false))
        refused("asset_is_generated", "asset_id" to mine.asset(image = true, "source_mode" to "OFFICIAL_API"))
        refused("asset_is_generated", "asset_id" to mine.asset(image = true, "status" to "PENDING", "ready_at" to null))
        refused("asset_is_generated", "asset_id" to other.asset(image = true))
        refused("asset_is_generated", "asset_id" to UUID.randomUUID())
        refused("size", "width" to 0)
        refused("size", "height" to 0)
        refused("step", "step" to "AUDIO", "job_id" to mine.job("AUDIO"), "asset_id" to mine.asset(image = false))
        assertEquals(0, jdbc.count("scene_assets WHERE channel_id = ?", mine.channel))

        insert("scene_assets", row)
        refused("step_key", "id" to UUID.randomUUID(), "job_id" to mine.job("IMAGE"), "asset_id" to mine.asset(image = true))
        val next = mine.reviewed.scenes[1]
        val shared = mapOf("id" to UUID.randomUUID(), "scene_id" to next, "job_id" to mine.job("IMAGE", scene = next))
        assertRejected("scene_assets_asset_key") { insert("scene_assets", row + shared) }
        insert("scene_assets", row + shared + ("asset_id" to mine.asset(image = true)))
        insert("scene_assets", mine.row("VIDEO"))
        // 새 제작은 앞 제작의 결과와 따로 센다
        val production = mine.reviewed.start().id
        val job = mine.job("IMAGE", "script_approval_id" to again, production = production)
        insert("scene_assets", mine.row("IMAGE") + ("production_id" to production) + ("job_id" to job))
    }

    /** 트리거가 먼저 거절해 드러나지 않는 제약이다. 트리거를 끈 트랜잭션은 거절된 뒤 함께 되돌아간다. */
    @Test
    fun `the keys refuse on their own what the trigger refuses first`() {
        val row = mine.row("IMAGE")
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) = assertRejected("scene_assets_$constraint") {
            transactions.executeWithoutResult {
                jdbc.sql("ALTER TABLE scene_assets DISABLE TRIGGER scene_assets_follow_production").update()
                insert("scene_assets", row + changes)
            }
        }
        refused("production_fk", "production_id" to UUID.randomUUID())
        refused("scene_fk", "scene_id" to UUID.randomUUID())
        refused("job_fk", "job_id" to UUID.randomUUID())
        refused("asset_fk", "asset_id" to UUID.randomUUID())
        insert("scene_assets", row)
        refused("job_key", "id" to UUID.randomUUID(), "step" to "VIDEO", "asset_id" to mine.asset(image = false))
        val enabled = "pg_trigger WHERE tgrelid = 'scene_assets'::regclass AND tgname = 'scene_assets_follow_production' AND tgenabled = 'O'"
        assertEquals(1, jdbc.count(enabled))
    }

    @Test
    fun `a scene of a production is regenerated once`() {
        val row = mine.regeneration()
        val other = Accepted(newChannel())
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("scene_regenerations_$constraint") { insert("scene_regenerations", row + changes) }
        refused("production_fk", "production_id" to other.production.id)
        refused("scene_fk", "scene_id" to other.scene)
        refused("job_fk", "job_id" to other.job("IMAGE"))

        insert("scene_regenerations", row)
        refused("pkey")
        // 그림과 영상을 함께 센다
        refused("pkey", "job_id" to mine.job("VIDEO"))
        insert("scene_regenerations", row + ("scene_id" to mine.reviewed.scenes[1]))
        insert("scene_regenerations", row + ("production_id" to mine.reviewed.start().id))
    }

    /** 같은 내용을 확인한 앞 제작이 그 장면에 만든 영상만 다시 쓴다. */
    @Test
    fun `a production reuses only what an earlier one with the same approval made for the scene`() {
        val made = mine.make()
        val next = mine.reviewed.start().id
        val row = mine.reuse(next, made)
        val other = Accepted(newChannel())
        val sibling = Accepted(mine.channel)
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("scene_reuses_$constraint") { insert("scene_reuses", row + changes) }

        refused("follow_production", "scene_asset_id" to mine.make("IMAGE"))
        refused("follow_production", "scene_asset_id" to mine.make(scene = mine.reviewed.scenes[1]))
        refused("follow_production", "scene_id" to mine.reviewed.scenes[1])
        refused("follow_production", "scene_asset_id" to UUID.randomUUID())
        // 다른 채널과 같은 채널의 다른 콘텐츠
        refused("follow_production", "channel_id" to other.channel)
        refused("follow_production", "scene_asset_id" to other.make(), "scene_id" to other.scene)
        refused("follow_production", "production_id" to other.reviewed.start().id)
        refused("follow_production", "production_id" to sibling.reviewed.start().id)
        // 만든 제작 자신과 그 앞의 제작
        refused("follow_production", "production_id" to mine.production.id)
        refused("follow_production", "production_id" to mine.production.id, "scene_asset_id" to mine.make(production = next, scene = mine.reviewed.scenes[1]))
        assertEquals(0, jdbc.count("scene_reuses WHERE channel_id = ?", mine.channel))

        insert("scene_reuses", row)
        refused("pkey")
        // 다시 쓴 제작 다음의 제작도 처음 만든 행을 가리킨다
        val third = mine.reviewed.start().id
        insert("scene_reuses", row + ("production_id" to third))
        // 제작이 만든 단계가 하나라도 있으면 다시 쓰는 장면이 아니다
        val fourth = mine.reviewed.start().id
        mine.make("IMAGE", production = fourth)
        refused("not_made", "production_id" to fourth)
    }

    /** 연결한 영상을 바꾸면 제작 승인의 해시가, 대본을 다시 승인하면 묶은 승인이 달라진다. */
    @Test
    fun `a production that approved something else reuses nothing`() {
        val made = mine.make()
        fun refused() = assertRejected("scene_reuses_follow_production") { insert("scene_reuses", mine.reuse(mine.reviewed.start().id, made)) }
        mine.reviewed.link(mine.reviewed.scenes[1])
        refused()
        val relinked = mine.make(production = mine.reviewed.start().id)
        val same = mine.reviewed.start().id
        insert("scene_reuses", mine.reuse(same, relinked))
        mine.reviewed.script.decide(mine.reviewed.revision)
        val again = mine.reviewed.start()
        val hashes = "approvals WHERE id IN (SELECT production_approval_id FROM productions WHERE id IN (?, ?))"
        assertEquals(1, jdbc.sql("SELECT count(DISTINCT subject_hash) FROM $hashes").params(same, again.id).query(Int::class.java).single())
        assertRejected("scene_reuses_follow_production") { insert("scene_reuses", mine.reuse(again.id, relinked)) }
    }

    /** 트리거가 먼저 거절해 드러나지 않는 제약이다. */
    @Test
    fun `the keys of a reuse refuse on their own what the trigger refuses first`() {
        val row = mine.reuse(mine.reviewed.start().id, mine.make())
        val other = Accepted(newChannel())
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) = assertRejected("scene_reuses_$constraint") {
            transactions.executeWithoutResult {
                jdbc.sql("ALTER TABLE scene_reuses DISABLE TRIGGER scene_reuses_follow_production").update()
                insert("scene_reuses", row + changes)
            }
        }
        refused("production_fk", "production_id" to other.production.id)
        refused("scene_asset_fk", "scene_asset_id" to other.make())
        refused("scene_asset_fk", "scene_asset_id" to mine.make(scene = mine.reviewed.scenes[1]))
        insert("scene_reuses", row)
    }

    @Test
    fun `scene results, reuses and regenerations never change`() {
        insert("scene_assets", mine.row("IMAGE"))
        insert("scene_regenerations", mine.regeneration())
        insert("scene_reuses", mine.reuse(mine.reviewed.start().id, mine.make()))
        listOf("scene_assets", "scene_regenerations", "scene_reuses").forEach { table ->
            listOf("UPDATE $table SET created_at = now()", "DELETE FROM $table").forEach {
                assertRejected("append-only table: $table") { jdbc.sql("$it WHERE channel_id = ?").param(mine.channel).update() }
            }
            // 가리키는 표를 빼면 트리거까지 가지 않고 거절된다
            val all = if (table == "scene_assets") "scene_assets, scene_reuses" else table
            assertRejected("append-only table: $table") { jdbc.sql("TRUNCATE $all").update() }
        }
    }

    /** 의도한 제약이 거절했는지 이름으로 확인한다. */
    private fun assertRejected(constraint: String, change: () -> Unit) {
        val failure = assertThrows(DataIntegrityViolationException::class.java) { change() }
        val reason = failure.mostSpecificCause.message.orEmpty()
        assertTrue(""""$constraint"""" in reason || reason.startsWith("ERROR: $constraint"), reason)
    }

    private fun insert(table: String, row: Map<String, Any?>) {
        val values = row.keys.joinToString { if (it == "input") "CAST(? AS jsonb)" else "?" }
        jdbc.sql("INSERT INTO $table (${row.keys.joinToString()}) VALUES ($values)").params(row.values.toList()).update()
    }

    private fun newChannel(): UUID = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
}
