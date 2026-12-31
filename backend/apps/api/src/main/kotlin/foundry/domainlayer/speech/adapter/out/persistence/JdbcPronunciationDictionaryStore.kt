package foundry.domainlayer.speech.adapter.out.persistence

import foundry.domainlayer.speech.application.port.out.PronunciationDictionaryStore
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.PronunciationDictionaryVersion
import foundry.domainlayer.speech.domain.model.PronunciationEntry
import foundry.global.persistence.instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `pronunciation_dictionaries` */
@Repository
class JdbcPronunciationDictionaryStore(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
) : PronunciationDictionaryStore {
    override fun findLatest(channelId: UUID): PronunciationDictionaryVersion? = jdbc
        .sql("SELECT * FROM pronunciation_dictionaries WHERE channel_id = :channelId ORDER BY version DESC LIMIT 1")
        .param("channelId", channelId)
        .query { rs, _ -> rs.toVersion() }
        .optional().getOrNull()

    /** 다른 트랜잭션이 같은 버전을 쓰는 중이면 끝날 때까지 기다린다. */
    override fun insert(
        channelId: UUID, version: Int, dictionary: PronunciationDictionary, createdBy: UUID, traceId: String,
    ): PronunciationDictionaryVersion? = jdbc
        .sql(
            """
            INSERT INTO pronunciation_dictionaries (channel_id, version, entries, created_by, trace_id)
            VALUES (:channelId, :version, CAST(:entries AS jsonb), :createdBy, :traceId)
            ON CONFLICT (channel_id, version) DO NOTHING
            RETURNING *
            """,
        )
        .param("channelId", channelId)
        .param("version", version)
        .param("entries", json.writeValueAsString(dictionary.entries.map { mapOf("written" to it.written, "spoken" to it.spoken) }))
        .param("createdBy", createdBy)
        .param("traceId", traceId)
        .query { rs, _ -> rs.toVersion() }
        .optional().getOrNull()

    /** DB 는 항목의 모양을 보지 않는다. 없거나 문자열이 아닌 값은 규칙에 어긋나는 빈 문자열로 읽어, 새 버전으로 고칠 수 있게 한다. */
    private fun ResultSet.toVersion() = PronunciationDictionaryVersion(
        version = getInt("version"),
        entries = json.readTree(getString("entries")).values()
            .map { PronunciationEntry(it.path("written").stringValue(""), it.path("spoken").stringValue("")) },
        updatedAt = instant("created_at"),
    )
}
