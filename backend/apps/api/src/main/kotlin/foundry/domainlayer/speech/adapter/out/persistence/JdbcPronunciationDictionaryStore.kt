package foundry.domainlayer.speech.adapter.out.persistence

import foundry.domainlayer.speech.application.port.out.PronunciationDictionaryStore
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.PronunciationDictionaryVersion
import foundry.domainlayer.speech.domain.model.PronunciationEntry
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val SELECT_BY_CHANNEL = "SELECT version, entries FROM pronunciation_dictionaries WHERE channel_id = :channelId"

/** `pronunciation_dictionaries` */
@Repository
class JdbcPronunciationDictionaryStore(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
) : PronunciationDictionaryStore {
    override fun findLatest(channelId: UUID): PronunciationDictionaryVersion? =
        jdbc.sql("$SELECT_BY_CHANNEL ORDER BY version DESC LIMIT 1").param("channelId", channelId)
            .query { rs, _ -> rs.toVersion() }.optional().getOrNull()

    override fun find(channelId: UUID, version: Int): PronunciationDictionaryVersion? =
        jdbc.sql("$SELECT_BY_CHANNEL AND version = :version").param("channelId", channelId).param("version", version)
            .query { rs, _ -> rs.toVersion() }.optional().getOrNull()

    override fun latestVersion(channelId: UUID): Int =
        jdbc.sql("SELECT COALESCE(max(version), 0) FROM pronunciation_dictionaries WHERE channel_id = :channelId")
            .param("channelId", channelId).query(Int::class.java).single()

    /** 다른 트랜잭션이 같은 버전을 쓰는 중이면 끝날 때까지 기다린다. */
    override fun insert(
        channelId: UUID, version: Int, dictionary: PronunciationDictionary, createdBy: UUID, traceId: String,
    ): Boolean = jdbc
        .sql(
            """
            INSERT INTO pronunciation_dictionaries (channel_id, version, entries, created_by, trace_id)
            VALUES (:channelId, :version, CAST(:entries AS jsonb), :createdBy, :traceId)
            ON CONFLICT (channel_id, version) DO NOTHING
            """,
        )
        .param("channelId", channelId)
        .param("version", version)
        .param("entries", json.writeValueAsString(dictionary.entries.map { mapOf("written" to it.written, "spoken" to it.spoken) }))
        .param("createdBy", createdBy)
        .param("traceId", traceId)
        .update() == 1

    /** 앱을 거치지 않고 넣은 행도 같은 규칙으로 다시 검사한다. */
    private fun ResultSet.toVersion() = PronunciationDictionaryVersion(
        getInt("version"),
        PronunciationDictionary.of(
            json.readTree(getString("entries")).values()
                .map { PronunciationEntry(it.required("written").stringValue(), it.required("spoken").stringValue()) },
        ),
    )
}
