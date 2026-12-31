package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.domain.model.ClaimSetDigest
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentPosition
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.Revision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSource
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.Scene
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** [toRevisionSummary] 가 읽는 열. `content_revisions` 를 `r` 로 두고 [CLAIM_SET_JOIN] 을 붙인다. */
internal const val REVISION_COLUMNS =
    "r.id AS revision_id, r.revision_no, r.title AS revision_title, r.scene_count, r.content_hash, " +
        "r.created_at AS revision_created_at, k.set_no AS claim_set_no, k.links_hash AS claim_links_hash, " +
        "k.topic_id AS claim_topic_id, k.research_revision AS claim_research_revision"

/** 지금 연결 묶음을 revision, 승인과 같은 문장에서 읽는다. 나눠 읽으면 그 사이 커밋한 묶음과 어긋난 승인 해시가 나온다. */
internal const val CLAIM_SET_JOIN =
    "LEFT JOIN LATERAL (SELECT set_no, links_hash, topic_id, research_revision FROM revision_claim_sets " +
        "WHERE revision_id = r.id ORDER BY set_no DESC LIMIT 1) k ON true"

private const val CONTENT_COLUMNS =
    "c.id, c.channel_id, c.topic_id, t.title AS topic_title, c.state, c.version, c.created_at, c.updated_at, c.archived_at, " +
        REVISION_COLUMNS

/** `contents` 나, 방금 쓴 행을 담은 CTE 를 `c` 로 두고 붙인다. */
private const val CONTENT_JOINS =
    "JOIN topics t ON t.id = c.topic_id LEFT JOIN content_revisions r ON r.id = c.current_revision_id $CLAIM_SET_JOIN"

/** 모든 콘텐츠보다 앞. PostgreSQL 은 UUID 를 부호 없이 비교하므로 모든 비트가 1 인 값이 가장 크다. */
private val START = ContentPosition(Instant.parse("9999-12-31T23:59:59.999999Z"), UUID(-1, -1))

internal fun ResultSet.toRevisionSummary() = RevisionSummary(
    id = uuid("revision_id"),
    revisionNo = getInt("revision_no"),
    title = getString("revision_title"),
    sceneCount = getInt("scene_count"),
    contentHash = getString("content_hash"),
    createdAt = instant("revision_created_at"),
    claims = getString("claim_links_hash")?.let {
        ClaimSetDigest(getInt("claim_set_no"), it, uuid("claim_topic_id"), getInt("claim_research_revision"))
    },
)

/** `contents`, `content_revisions`, `scenes`, `content_revision_sources` */
@Repository
class JdbcContentStore(private val jdbc: JdbcClient) : ContentStore {
    /** 주제를 잠그고 상태를 확인한다. 잠그지 않으면 그 사이 반려된 주제에도 콘텐츠가 생긴다. */
    override fun insert(id: UUID, topicId: UUID, state: ContentState): Content? = jdbc
        .sql(
            """
            WITH c AS (
                INSERT INTO contents (id, channel_id, topic_id, state)
                SELECT :id, channel_id, id, :state FROM topics WHERE id = :topicId AND status IN (:allowed)
                FOR SHARE
                RETURNING *
            )
            SELECT $CONTENT_COLUMNS FROM c $CONTENT_JOINS
            """,
        )
        .param("id", id)
        .param("topicId", topicId)
        .param("state", state.name)
        .param("allowed", TopicStatus.entries.filter { it.allowsContent }.map { it.name })
        .query { rs, _ -> rs.toContent() }
        .optional().getOrNull()

    override fun findByMember(contentId: UUID, userId: UUID): Content? = jdbc
        .sql(
            """
            SELECT $CONTENT_COLUMNS FROM contents c $CONTENT_JOINS
            JOIN channel_members m ON m.channel_id = c.channel_id AND m.user_id = :userId
            WHERE c.id = :contentId
            """,
        )
        .param("contentId", contentId)
        .param("userId", userId)
        .query { rs, _ -> rs.toContent() }
        .optional().getOrNull()

    override fun findByRevisionAndMember(revisionId: UUID, userId: UUID): Content? = jdbc
        .sql(
            """
            SELECT $CONTENT_COLUMNS FROM contents c $CONTENT_JOINS
            JOIN channel_members m ON m.channel_id = c.channel_id AND m.user_id = :userId
            WHERE c.id = (SELECT content_id FROM content_revisions WHERE id = :revisionId)
            """,
        )
        .param("revisionId", revisionId)
        .param("userId", userId)
        .query { rs, _ -> rs.toContent() }
        .optional().getOrNull()

    override fun findRevisionByMember(contentId: UUID, revisionNo: Int, userId: UUID): Revision? {
        val rows = jdbc
            .sql(
                """
                SELECT r.channel_id, $REVISION_COLUMNS,
                    s.id AS scene_id, s.seq, s.duration_ms, s.narration, s.caption, s.image_prompt, s.video_prompt,
                    o.conversation_id, o.message_id, o.scene_seq, o.template_id, o.template_version,
                    o.provider, o.model, o.imported_from
                FROM content_revisions r $CLAIM_SET_JOIN
                JOIN channel_members m ON m.channel_id = r.channel_id AND m.user_id = :userId
                JOIN scenes s ON s.revision_id = r.id
                LEFT JOIN content_revision_sources o ON o.revision_id = r.id
                WHERE r.content_id = :contentId AND r.revision_no = :revisionNo
                ORDER BY s.seq
                """,
            )
            .param("contentId", contentId)
            .param("revisionNo", revisionNo)
            .param("userId", userId)
            .query { rs, _ ->
                val replacedSeq = rs.getObject("scene_seq", Int::class.javaObjectType)
                Revision(
                    rs.uuid("channel_id"), contentId, rs.toRevisionSummary(), listOf(rs.toScene()), rs.toRevisionSource(), replacedSeq,
                )
            }
            .list()
        return rows.firstOrNull()?.let {
            Revision(it.channelId, contentId, it.summary, rows.flatMap(Revision::scenes), it.source, it.replacedSeq)
        }
    }

    override fun findSceneCount(channelId: UUID, revisionId: UUID): Int? = jdbc
        .sql("SELECT scene_count FROM content_revisions WHERE id = ? AND channel_id = ?")
        .params(revisionId, channelId)
        .query(Int::class.java).optional().getOrNull()

    override fun findByChannel(
        channelId: UUID,
        state: ContentState?,
        after: ContentPosition?,
        limit: Int,
        archived: Boolean,
        q: String?,
    ): List<Content> = jdbc
        .sql(
            """
            SELECT $CONTENT_COLUMNS FROM contents c $CONTENT_JOINS
            WHERE c.channel_id = :channelId
              AND (c.archived_at IS NOT NULL) = :archived
              AND (CAST(:q AS text) IS NULL OR strpos(lower(t.title), lower(:q)) > 0
                   OR strpos(lower(r.title), lower(:q)) > 0)
              AND (CAST(:state AS varchar) IS NULL OR c.state = :state)
              AND (c.created_at, c.id) < (:afterCreatedAt, :afterId)
            ORDER BY c.created_at DESC, c.id DESC
            LIMIT :limit
            """,
        )
        .param("channelId", channelId)
        .param("state", state?.name)
        .param("archived", archived)
        .param("q", q)
        .param("afterCreatedAt", (after ?: START).createdAt.atOffset(ZoneOffset.UTC))
        .param("afterId", (after ?: START).id)
        .param("limit", limit)
        .query { rs, _ -> rs.toContent() }
        .list()

    /**
     * 잠근 뒤 새 문장으로 읽는다. 조인에 잠금을 바로 붙이면 앞 트랜잭션을 기다린 경우 `c` 만 최신이고
     * revision 과 연결 묶음은 기다리기 전의 행이라, 현재 revision 이 없는 것처럼 보이거나 바뀐 연결을 놓친다.
     * 이 콘텐츠를 FK 로 가리키는 행의 INSERT 는 막지 않는다.
     */
    override fun lock(channelId: UUID, contentId: UUID): Content? {
        jdbc.sql("SELECT id FROM contents WHERE id = :contentId AND channel_id = :channelId FOR NO KEY UPDATE")
            .param("contentId", contentId)
            .param("channelId", channelId)
            .query { rs, _ -> rs.uuid("id") }
            .optional().getOrNull() ?: return null
        return jdbc.sql("SELECT $CONTENT_COLUMNS FROM contents c $CONTENT_JOINS WHERE c.id = :contentId")
            .param("contentId", contentId)
            .query { rs, _ -> rs.toContent() }
            .single()
    }

    override fun requireActiveTarget(channelId: UUID, contentId: UUID) {
        jdbc.sql("SELECT require_active_target(?, ?)").params(channelId, contentId).query { _, _ -> Unit }.single()
    }

    override fun appendRevision(
        content: Content,
        draft: RevisionDraft,
        contentHash: String,
        state: ContentState,
        source: RevisionSource?,
        replacedSeq: Int?,
    ): Content {
        val revisionId = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO content_revisions (id, channel_id, content_id, revision_no, title, scene_count, content_hash)
            VALUES (:id, :channelId, :contentId, :revisionNo, :title, :sceneCount, :contentHash)
            """,
        )
            .param("id", revisionId)
            .param("channelId", content.channelId)
            .param("contentId", content.id)
            .param("revisionNo", (content.currentRevision?.revisionNo ?: 0) + 1)
            .param("title", draft.title)
            .param("sceneCount", draft.scenes.size)
            .param("contentHash", contentHash)
            .update()
        insertScenes(content.channelId, revisionId, draft.scenes)
        if (replacedSeq != null) {
            copyUnchangedVideos(checkNotNull(content.currentRevision).id, revisionId, replacedSeq)
        }
        // 출처가 장면의 자리를 FK 로 가리켜 장면보다 먼저 넣을 수 없다
        source?.let { insertSource(content.channelId, revisionId, it, replacedSeq) }
        return jdbc
            .sql(
                """
                WITH c AS (
                    UPDATE contents
                    SET state = :state, current_revision_id = :revisionId, version = version + 1, updated_at = now()
                    WHERE id = :contentId AND version = :version
                    RETURNING *
                )
                SELECT $CONTENT_COLUMNS FROM c $CONTENT_JOINS
                """,
            )
            .param("state", state.name)
            .param("revisionId", revisionId)
            .param("contentId", content.id)
            .param("version", content.version)
            .query { rs, _ -> rs.toContent() }
            .single()
    }

    override fun changeState(content: Content, state: ContentState) {
        val changed = jdbc
            .sql(
                """
                UPDATE contents SET state = :state, version = version + 1, updated_at = clock_timestamp()
                WHERE id = :contentId AND version = :version
                """,
            )
            .param("state", state.name)
            .param("contentId", content.id)
            .param("version", content.version)
            .update()
        check(changed == 1) { "잠그지 않은 콘텐츠의 상태를 바꾸려 했습니다: ${content.id}" }
    }

    /** 장면마다 왕복하지 않게 한 문장으로 넣는다. */
    private fun insertScenes(channelId: UUID, revisionId: UUID, scenes: List<SceneDraft>) {
        val rows = scenes.joinToString { "(?, ?, ?, ?, ?, ?, ?, ?, ?)" }
        val values = scenes.flatMapIndexed { index, scene ->
            listOf(
                UUID.randomUUID(), channelId, revisionId, index + 1, scene.durationMs,
                scene.narration, scene.caption, scene.imagePrompt, scene.videoPrompt,
            )
        }
        jdbc.sql(
            """
            INSERT INTO scenes
                (id, channel_id, revision_id, seq, duration_ms, narration, caption, image_prompt, video_prompt)
            VALUES $rows
            """,
        ).params(values).update()
    }

    // 장면 하나를 교체한 경우에만 나머지 자리의 내용이 동일하다고 보장된다. 글과 파일이 같으므로 목소리를 확인한 기록도 옮긴다.
    private fun copyUnchangedVideos(previous: UUID, revisionId: UUID, replacedSeq: Int) {
        jdbc.sql(
            """
            INSERT INTO scene_videos
                (channel_id, scene_id, asset_id, tool, visible_watermark, width, height, duration_ms,
                 audio_asset_id, voice_checked_asset_id)
            SELECT v.channel_id, n.id, v.asset_id, v.tool, v.visible_watermark, v.width, v.height, v.duration_ms,
                   v.audio_asset_id, v.voice_checked_asset_id
            FROM scenes p
            JOIN scene_videos v ON v.scene_id = p.id AND v.channel_id = p.channel_id
            JOIN scenes n ON n.channel_id = p.channel_id AND n.seq = p.seq
            WHERE p.revision_id = ? AND n.revision_id = ? AND p.seq <> ?
            """,
        ).params(previous, revisionId, replacedSeq).update()
    }

    private fun insertSource(channelId: UUID, revisionId: UUID, source: RevisionSource, replacedSeq: Int?) {
        jdbc.sql(
            """
            INSERT INTO content_revision_sources
                (revision_id, channel_id, conversation_id, message_id, scene_seq, template_id, template_version,
                 provider, model, imported_from)
            VALUES
                (:revisionId, :channelId, :conversationId, :messageId, :sceneSeq, :templateId, :templateVersion,
                 :provider, :model, :importedFrom)
            """,
        )
            .param("revisionId", revisionId)
            .param("channelId", channelId)
            .param("conversationId", source.conversationId)
            .param("messageId", source.messageId)
            .param("sceneSeq", replacedSeq)
            .param("templateId", source.templateId)
            .param("templateVersion", source.templateVersion)
            .param("provider", source.provider)
            .param("model", source.model)
            .param("importedFrom", source.importedFrom)
            .update()
    }

    private fun ResultSet.toContent() = Content(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        topicId = uuid("topic_id"),
        topicTitle = getString("topic_title"),
        state = ContentState.valueOf(getString("state")),
        version = getInt("version"),
        // 아직 없으면 LEFT JOIN 이 모든 컬럼을 NULL 로 채운다
        currentRevision = if (getObject("revision_id") == null) null else toRevisionSummary(),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at"),
        archivedAt = instantOrNull("archived_at"),
    )

    private fun ResultSet.toScene() = Scene(
        id = uuid("scene_id"),
        seq = getInt("seq"),
        content = SceneDraft(
            durationMs = getInt("duration_ms"),
            narration = getString("narration"),
            caption = getString("caption"),
            imagePrompt = getString("image_prompt"),
            videoPrompt = getString("video_prompt"),
        ),
    )

    /** 직접 편집한 revision 이면 LEFT JOIN 이 모든 컬럼을 NULL 로 채운다. */
    private fun ResultSet.toRevisionSource(): RevisionSource? = getObject("conversation_id", UUID::class.java)?.let {
        RevisionSource(
            conversationId = it,
            messageId = uuid("message_id"),
            templateId = getObject("template_id", UUID::class.java),
            templateVersion = getObject("template_version", Int::class.javaObjectType),
            provider = getString("provider"),
            model = getString("model"),
            importedFrom = getString("imported_from"),
        )
    }
}
