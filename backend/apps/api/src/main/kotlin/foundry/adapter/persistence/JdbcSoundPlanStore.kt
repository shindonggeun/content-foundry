package foundry.adapter.persistence

import foundry.application.audio.AudioTrackKind
import foundry.application.audio.NewSoundPlan
import foundry.application.audio.PlannedSound
import foundry.application.audio.RightsBlockReason
import foundry.application.audio.RightsBlocker
import foundry.application.audio.RightsDecision
import foundry.application.audio.SoundPlan
import foundry.application.audio.SoundPlanCheck
import foundry.application.audio.SoundPlanStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `sound_plans`, `sound_plan_items` */
@Repository
class JdbcSoundPlanStore(private val jdbc: JdbcClient) : SoundPlanStore {
    override fun revisionBelongs(contentId: UUID, revisionId: UUID): Boolean = jdbc
        .sql("SELECT EXISTS (SELECT 1 FROM content_revisions WHERE content_id = :contentId AND id = :revisionId)")
        .param("contentId", contentId)
        .param("revisionId", revisionId)
        .query(Boolean::class.java)
        .single()

    override fun findLatest(revisionId: UUID): SoundPlan? {
        val plan = jdbc
            .sql(
                """
                SELECT id, content_id, plan_no, input_hash FROM sound_plans
                WHERE revision_id = :revisionId ORDER BY plan_no DESC LIMIT 1
                """,
            )
            .param("revisionId", revisionId)
            .query { rs, _ ->
                SoundPlan(
                    rs.uuid("id"), rs.uuid("content_id"), revisionId, rs.getInt("plan_no"), rs.getString("input_hash"),
                    music = null, effects = emptyList(),
                )
            }
            .optional().getOrNull() ?: return null
        val sounds = jdbc
            .sql(
                """
                SELECT i.role, i.track_id, t.asset_id, i.start_ms, a.duration_ms, i.gain_db
                FROM sound_plan_items i
                JOIN audio_tracks t ON t.id = i.track_id
                JOIN assets a ON a.id = t.asset_id
                WHERE i.plan_id = :planId
                ORDER BY i.seq
                """,
            )
            .param("planId", plan.id)
            .query { rs, _ -> AudioTrackKind.valueOf(rs.getString("role")) to rs.toSound() }
            .list()
            .groupBy({ it.first }, { it.second })
        return plan.copy(
            music = sounds[AudioTrackKind.MUSIC]?.single(),
            effects = sounds[AudioTrackKind.EFFECT].orEmpty(),
        )
    }

    override fun latestMusicOf(contentId: UUID): UUID? = jdbc
        .sql(
            """
            SELECT i.track_id
            FROM (SELECT id FROM sound_plans WHERE content_id = :contentId ORDER BY plan_no DESC LIMIT 1) p
            JOIN sound_plan_items i ON i.plan_id = p.id AND i.role = 'MUSIC'
            """,
        )
        .param("contentId", contentId)
        .query { rs, _ -> rs.uuid("track_id") }
        .optional().getOrNull()

    override fun lastMusicUse(channelId: UUID, exceptContentId: UUID): Map<UUID, Instant> = jdbc
        .sql(
            """
            SELECT i.track_id, max(p.created_at) AS used_at
            FROM (
                SELECT DISTINCT ON (content_id) id, created_at FROM sound_plans
                WHERE channel_id = :channelId AND content_id <> :exceptContentId
                ORDER BY content_id, plan_no DESC
            ) p
            JOIN sound_plan_items i ON i.plan_id = p.id AND i.role = 'MUSIC'
            GROUP BY i.track_id
            """,
        )
        .param("channelId", channelId)
        .param("exceptContentId", exceptContentId)
        .query { rs, _ -> rs.uuid("track_id") to rs.instant("used_at") }
        .list().toMap()

    override fun insert(plan: NewSoundPlan): SoundPlan {
        val id = UUID.randomUUID()
        val planNo = jdbc
            .sql(
                """
                INSERT INTO sound_plans (id, channel_id, content_id, revision_id, plan_no, input_hash)
                SELECT :id, :channelId, :contentId, :revisionId, COALESCE(max(plan_no), 0) + 1, :inputHash
                FROM sound_plans WHERE content_id = :contentId
                RETURNING plan_no
                """,
            )
            .param("id", id)
            .param("channelId", plan.channelId)
            .param("contentId", plan.contentId)
            .param("revisionId", plan.revisionId)
            .param("inputHash", plan.inputHash)
            .query(Int::class.java)
            .single()
        insertItems(plan, id)
        return SoundPlan(id, plan.contentId, plan.revisionId, planNo, plan.inputHash, plan.music, plan.effects)
    }

    /** 음악은 `seq` 0, 효과음은 1 부터다. 효과음마다 왕복하지 않게 한 문장으로 넣는다. */
    private fun insertItems(plan: NewSoundPlan, planId: UUID) {
        val items = listOfNotNull(plan.music?.let { Triple(0, AudioTrackKind.MUSIC, it) }) +
            plan.effects.mapIndexed { index, effect -> Triple(index + 1, AudioTrackKind.EFFECT, effect) }
        if (items.isEmpty()) return
        val rows = items.joinToString { "(?, ?, ?, ?, ?, ?, ?)" }
        val values = items.flatMap { (seq, role, sound) ->
            listOf(planId, plan.channelId, seq, role.name, sound.trackId, sound.startMs, sound.gainDb)
        }
        jdbc.sql("INSERT INTO sound_plan_items (plan_id, channel_id, seq, role, track_id, start_ms, gain_db) VALUES $rows")
            .params(values).update()
    }

    override fun check(channelId: UUID, planId: UUID, at: Instant?): SoundPlanCheck? {
        val rows = jdbc
            .sql(
                """
                SELECT t.id AS track_id, t.asset_id, t.title, r.decision, r.attribution_text, r.expires_at,
                    r.expires_at <= COALESCE(CAST(:at AS timestamptz), now()) AS expired
                FROM sound_plans p
                LEFT JOIN sound_plan_items i ON i.plan_id = p.id
                LEFT JOIN audio_tracks t ON t.id = i.track_id
                $LATEST_RIGHTS
                WHERE p.id = :planId AND p.channel_id = :channelId
                ORDER BY i.seq
                """,
            )
            .param("planId", planId)
            .param("channelId", channelId)
            .param("at", at?.atOffset(ZoneOffset.UTC))
            .query { rs, _ -> rs.toBlocker() to rs.getString("attribution_text") }
            .list()
        if (rows.isEmpty()) return null
        return SoundPlanCheck(
            blockers = rows.mapNotNull { it.first }.distinctBy { it.trackId },
            attributions = rows.mapNotNull { it.second }.distinct(),
        )
    }

    private fun ResultSet.toBlocker(): RightsBlocker? {
        val decision = getString("decision")
        val reason = when {
            // 항목이 없는 계획은 LEFT JOIN 이 트랙 없는 행 하나를 만든다
            getObject("track_id") == null -> return null
            decision == null -> RightsBlockReason.UNCONFIRMED
            decision != RightsDecision.CLEARED.name -> RightsBlockReason.NOT_PUBLISHABLE
            getBoolean("expired") -> RightsBlockReason.EXPIRED
            else -> return null
        }
        // 만료 시각은 CLEARED 기록에만 있다
        return RightsBlocker(uuid("track_id"), uuid("asset_id"), getString("title"), reason, instantOrNull("expires_at"))
    }

    private fun ResultSet.toSound() = PlannedSound(
        trackId = uuid("track_id"),
        assetId = uuid("asset_id"),
        startMs = getInt("start_ms"),
        durationMs = getInt("duration_ms"),
        gainDb = getInt("gain_db"),
    )
}
