package foundry.domainlayer.speech.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.global.hash.stableHash
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestPostgres
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.approvedSettings
import foundry.support.blocksAnother
import foundry.support.count
import foundry.support.insertDecision
import foundry.support.randomSlug
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private typealias Row = Map<String, Any?>
private const val VOICE = "fake-ko"

/** V32 의 줄 음성과 트랙. 앱이 만들지 않는 행도 거절하는지 SQL 로 확인한다. 계획은 [NarrationPlanPostgresTest] 가 본다. */
@PostgresApiTest
class NarrationTablesPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
    private val approvals: ScriptApprovals,
) {
    private lateinit var owner: TestUser
    private lateinit var mine: Script

    /** 음색을 고른 채널에서 승인한 대본. 장면은 둘이다. */
    private inner class Script(val channel: UUID = channelWithVoice()) {
        val reviewed = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), channel)
        val revision = reviewed.edit()
        val approval = reviewed.decide(revision)
        val scenes = scenesOf(revision)

        /** 두 장면을 세 줄로 읽는 계획. */
        fun track(): Row = mapOf(
            "id" to UUID.randomUUID(), "channel_id" to channel, "revision_id" to revision.id,
            "script_approval_id" to approval, "voice_id" to VOICE, "line_count" to 3, "input_hash" to randomHash(),
        )

        fun lines(track: Row): List<Row> = listOf(scenes[0], scenes[0], scenes[1]).mapIndexed { index, scene ->
            mapOf(
                "track_id" to track["id"], "line_no" to index + 1, "channel_id" to channel, "scene_id" to scene,
                "display_text" to "API\n2초", "narration_text" to "API 2초", "spoken_text" to "에이피아이 2초",
                "line_key" to randomHash(),
            )
        }
    }

    @BeforeEach
    fun approveScript() {
        owner = jdbc.addUser(passwords)
        mine = Script()
    }

    @Test
    fun `a line keeps its code point count and is stored once per key and file`() {
        // 코드 포인트는 넷인데 UTF-16 으로는 일곱이다
        val text = "가👍🏽😀"
        val row = lineRow(text)
        assertEquals(4 to 7, row["character_count"] to text.length)
        listOf(7, 3).forEach { refusedLine("narration_lines_character_count", row, "character_count" to it) }
        insert("narration_lines", row)
        insert("narration_lines", lineRow("가".repeat(1000), "duration_ms" to 60_000))

        val copy = arrayOf("id" to UUID.randomUUID(), "asset_id" to wav())
        refusedLine("narration_lines_key", row, *copy)
        refusedLine("narration_lines_asset_key", row, "id" to UUID.randomUUID(), "line_key" to randomHash())
        // 같은 문구라도 채널이 다르면 따로 만든다
        val other = channelWithVoice()
        insert("narration_lines", row + copy + mapOf("channel_id" to other, "asset_id" to wav(channel = other)))
    }

    @Test
    fun `line values are checked`() {
        val row = lineRow()
        refusedLine("narration_lines_key_format", row, "line_key" to "A".repeat(64))
        refusedLine("narration_lines_mock_not_commercial", row, "commercial_use" to true)
        refusedLine("narration_lines_spoken_not_blank", row, "spoken_text" to " \n　", "character_count" to 3)
        // 같은 값의 파일을 붙여 파일 검사가 먼저 거절하지 않게 한다
        refusedLine("narration_lines_source_mode", row, "source_mode" to "LOCAL", "asset_id" to wav("source_mode" to "LOCAL"))
        refusedLine("narration_lines_duration", row, "duration_ms" to 60_001, "asset_id" to wav("duration_ms" to 60_001))
    }

    /** DB 의 `\s` 가 앱보다 넓으면 앱이 받은 문구가 여기서 500 이 된다. */
    @Test
    fun `the database sees no blank that the app would accept`() {
        val blanks = jdbc.sql(
            "SELECT i FROM generate_series(1, 1114111) i WHERE i NOT BETWEEN 55296 AND 57343 AND chr(i) !~ '\\S'",
        ).query { rs, _ -> rs.getInt(1) }.list()
        assertTrue(0x3000 in blanks && blanks.size > 6, "$blanks")
        val appBlank = Regex("""(?U)\s""")
        assertEquals(emptyList<Int>(), blanks.filterNot { appBlank.matches(String(Character.toChars(it))) })
    }

    @Test
    fun `a line needs a ready wav of its channel with the same length source and rights`() {
        val row = lineRow()
        val unusable = listOf(
            wav("status" to "PENDING", "ready_at" to null), wav("status" to "EXPIRED", "ready_at" to null),
            wav("media_type" to "audio/mpeg"), wav("kind" to "VIDEO", "media_type" to "video/mp4"),
            wav("duration_ms" to 701), wav("source_mode" to "OFFICIAL_API"),
            wav(channel = channelWithVoice()), UUID.randomUUID(),
        )
        // 다른 채널의 파일과 없는 파일의 답이 같다
        assertEquals(1, unusable.map { refusedLine("narration_lines_asset_is_speech", row, "asset_id" to it) }.toSet().size)

        val official = row + ("source_mode" to "OFFICIAL_API")
        fun file(rights: String) = "asset_id" to wav("source_mode" to "OFFICIAL_API", "rights_status" to rights)
        listOf("CLEARED", "REVIEW_REQUIRED").forEach { refusedLine("narration_lines_asset_is_speech", official, file(it)) }
        insert("narration_lines", official + file("NOT_PUBLISHABLE"))
        insert("narration_lines", lineRow() + ("source_mode" to "OFFICIAL_API") + ("commercial_use" to true) + file("CLEARED"))
    }

    /** 권리를 바꾸는 중이면 끝나기를 기다렸다가 바뀐 값으로 판단한다. */
    @Test
    fun `a line waits for a rights change of its file`() {
        val row = lineRow() + ("source_mode" to "OFFICIAL_API") +
            ("asset_id" to wav("source_mode" to "OFFICIAL_API", "rights_status" to "NOT_PUBLISHABLE"))
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            val change = "UPDATE assets SET rights_status = 'CLEARED' WHERE id = '${row["asset_id"]}'"
            holder.createStatement().use { it.executeUpdate(change) }
            val refused = CompletableFuture.runAsync { refusedLine("narration_lines_asset_is_speech", row) }
            await().atMost(Duration.ofSeconds(20)).until { holder.blocksAnother() }
            holder.commit()
            refused.get(20, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `a track follows one approval of its revision and voice`() {
        val track = mine.track()
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("narration_tracks", track + changes) }
        val follow = "narration_tracks_follow_approval"
        val (channel, hash) = mine.channel to stableHash("a")
        val declined = mine.reviewed.edit()
        val rejection = mine.reviewed.decide(declined, ApprovalDecision.REJECT)
        val silent = mine.reviewed.edit()
        // V30 전의 승인처럼 제작 설정을 적지 않은 승인
        val withoutVoice = jdbc.insertDecision(channel, silent.id, silent.revisionNo, hash, 1, "APPROVE", owner.id)
        val foreign = Script()
        val answers = listOf(
            rejected(follow, "voice_id" to "other-ko"),
            rejected(follow, "script_approval_id" to rejection, "revision_id" to declined.id),
            rejected(follow, "script_approval_id" to withoutVoice, "revision_id" to silent.id),
            rejected(follow, "script_approval_id" to foreign.approval, "revision_id" to foreign.revision.id),
            rejected(follow, "script_approval_id" to UUID.randomUUID()),
        )
        assertEquals(1, answers.toSet().size, "다른 채널의 승인과 없는 승인의 답이 같다")
        rejected("narration_tracks_approval_fk", "revision_id" to declined.id)
        rejected("narration_tracks_input_hash_format", "input_hash" to "A".repeat(64))
        listOf(0, 201).forEach { rejected("narration_tracks_line_count", "line_count" to it) }

        insert("pronunciation_dictionaries", dictionaryRow(foreign.channel))
        rejected("narration_tracks_dictionary_fk", "dictionary_version" to 1)
        insert("pronunciation_dictionaries", dictionaryRow(channel))
        val stored = track + ("dictionary_version" to 1)
        insertTrack(stored, mine.lines(stored))
        rejected("narration_tracks_input_key", "id" to UUID.randomUUID())
    }

    /** 앱의 해석(`ProductionSettingsValues.voiceSource`)과 V36 의 트리거가 같은 승인을 받아야 한다. */
    @ParameterizedTest
    @CsvSource(
        nullValues = ["-"],
        value = [
            "-, -, false", "-, fake-ko, true",
            "SCENE_VIDEO, -, false", "SCENE_VIDEO, fake-ko, false",
            "APP_SPEECH, -, false", "APP_SPEECH, fake-ko, true",
        ],
    )
    fun `a track is accepted exactly when the app reads the approval as app speech`(
        source: String?, voice: String?, accepted: Boolean,
    ) {
        val channel = mine.channel
        val chosen = mapOf("voice_source" to source)
        insert("channel_production_settings", mapOf("channel_id" to channel, "version" to 3, "voice_id" to voice) + chosen)
        val revision = mine.reviewed.edit()
        val approval = jdbc.insertDecision(
            channel, revision.id, revision.revisionNo, scriptSubjectHash(revision, evidenceApprovalId = null), no = 1, "APPROVE", owner.id,
            jdbc.approvedSettings(channel) + chosen,
        )
        val read = checkNotNull(approvals.findEffective(channel, revision.id)?.productionSettings?.values)
        assertEquals(accepted, read.voiceSource == VoiceSource.APP_SPEECH && read.voiceId == VOICE)

        val track = mine.track() + mapOf("revision_id" to revision.id, "script_approval_id" to approval)
        val insertion = {
            transactions.executeWithoutResult {
                // 줄은 넣지 않으므로 커밋하지 않는다
                it.setRollbackOnly()
                insert("narration_tracks", track)
            }
        }
        if (accepted) insertion() else assertRejected("narration_tracks_follow_approval", insertion)
    }

    @Test
    fun `track lines stay in the scenes of their revision`() {
        val track = mine.track()
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insertTrack(track, listOf(mine.lines(track).first() + changes)) }
        listOf("display_text", "narration_text", "spoken_text").forEach { rejected("narration_track_lines_texts", it to " ") }
        rejected("narration_track_lines_key_format", "line_key" to "A".repeat(64))
        rejected("narration_track_lines_line_no", "line_no" to 0)

        val fit = "narration_track_lines_fit_track"
        val foreign = Script()
        val sibling = scenesOf(mine.reviewed.edit()).first()
        val answers = listOf(sibling, foreign.scenes.first(), UUID.randomUUID()).map { rejected(fit, "scene_id" to it) } +
            rejected(fit, "line_no" to 4) + rejected(fit, "track_id" to UUID.randomUUID()) +
            // 다른 채널의 줄로 내 트랙을 가리킨다
            rejected(fit, "channel_id" to foreign.channel, "scene_id" to foreign.scenes.first())
        assertEquals(1, answers.toSet().size)
    }

    @Test
    fun `a track commits only with every line and every scene`() {
        val track = mine.track()
        val lines = mine.lines(track)
        val complete = "narration_tracks_lines_complete"
        // 줄이 없거나, 마지막이나 가운데 줄이 빠졌거나, 줄 수는 맞지만 둘째 장면이 빠졌다
        val sceneMissing = lines.map { it + ("scene_id" to mine.scenes[0]) }
        listOf(emptyList(), lines.dropLast(1), lines - lines[1], sceneMissing).forEach {
            assertRejected(complete) { insertTrack(track, it) }
        }
        assertRejected("narration_track_lines_pkey") { insertTrack(track, lines + lines[0]) }
        assertEquals(0, jdbc.count("narration_tracks WHERE channel_id = ?", mine.channel))
        insertTrack(track, lines)
    }

    /** 완성 검사는 트랙을 넣을 때 한 번뿐이다. 그 뒤에는 넣을 수 있는 번호가 남지 않는다. */
    @Test
    fun `no line can join a track later or from another transaction`() {
        val track = mine.track()
        val lines = mine.lines(track)
        fun join(no: Int) = insert("narration_track_lines", lines.last() + ("line_no" to no))
        transactions.executeWithoutResult {
            insert("narration_tracks", track)
            lines.take(2).forEach { insert("narration_track_lines", it) }
            // 아직 커밋하지 않은 트랙의 빈자리를 다른 연결이 채우려 한다
            CompletableFuture.runAsync { assertRejected("narration_track_lines_fit_track") { join(3) } }.get(20, TimeUnit.SECONDS)
            insert("narration_track_lines", lines[2])
        }
        assertRejected("narration_track_lines_line_no") { join(0) }
        (1..3).forEach { assertRejected("narration_track_lines_pkey") { join(it) } }
        listOf(4, 201).forEach { assertRejected("narration_track_lines_fit_track") { join(it) } }
        assertEquals(3, jdbc.count("narration_track_lines WHERE channel_id = ?", mine.channel))
    }

    /** 채널 경계의 FK 는 트리거가 먼저 거절해 보이지 않는다. 트리거를 끈 트랜잭션에서 확인하고 되돌린다. */
    @Test
    fun `channel foreign keys hold without the triggers`() {
        val foreign = Script()
        val track = mine.track()
        insertTrack(track, mine.lines(track))
        fun rejected(constraint: String, table: String, trigger: String, row: Row) = assertRejected("${table}_$constraint") {
            transactions.executeWithoutResult {
                jdbc.sql("ALTER TABLE $table DISABLE TRIGGER ${table}_$trigger").update()
                insert(table, row)
            }
        }
        rejected("asset_fk", "narration_lines", "asset_is_speech", lineRow() + ("asset_id" to wav(channel = foreign.channel)))
        val theirs = mine.track() + mapOf("script_approval_id" to foreign.approval, "revision_id" to foreign.revision.id)
        rejected("approval_fk", "narration_tracks", "follow_approval", theirs)
        val line = mine.lines(track).last() + mapOf("line_no" to 4, "scene_id" to foreign.scenes.first())
        rejected("scene_fk", "narration_track_lines", "fit_track", line)
        rejected("track_fk", "narration_track_lines", "fit_track", line + ("channel_id" to foreign.channel))
    }

    @Test
    fun `dictionaries hold a list of at most five hundred entries per version`() {
        val row = dictionaryRow(mine.channel)
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("pronunciation_dictionaries_$constraint") { insert("pronunciation_dictionaries", row + changes) }
        rejected("version", "version" to 0)
        fun entries(size: Int) = "entries" to List(size) { "{}" }.joinToString(",", "[", "]")
        listOf("{}", "null", "\"API\"").map { "entries" to it }.plus(entries(501)).forEach { rejected("entries", it) }
        insert("pronunciation_dictionaries", row + entries(500))
        rejected("pkey")
    }

    @Test
    fun `narration rows never change`() {
        insert("pronunciation_dictionaries", dictionaryRow(mine.channel))
        insert("narration_lines", lineRow())
        mine.track().let { insertTrack(it, mine.lines(it)) }
        mapOf(
            "pronunciation_dictionaries" to "entries = '[]'", "narration_lines" to "commercial_use = true",
            "narration_tracks" to "voice_id = 'other-ko'", "narration_track_lines" to "display_text = '변경'",
        ).forEach { (table, change) ->
            listOf("UPDATE $table SET $change WHERE channel_id = ?", "DELETE FROM $table WHERE channel_id = ?").forEach {
                assertRejected("append-only table: $table") { jdbc.sql(it).param(mine.channel).update() }
            }
            // 가리키는 테이블이 있으면 CASCADE 없이는 다른 오류가 먼저 난다
            assertRejected("append-only table: $table") { jdbc.sql("TRUNCATE $table CASCADE").update() }
        }
    }

    private fun refusedLine(constraint: String, row: Row, vararg changes: Pair<String, Any?>) =
        assertRejected(constraint) { insert("narration_lines", row + changes) }

    /** 의도한 제약이 거절했는지 이름으로 확인하고 그 답을 돌려준다. */
    private fun assertRejected(constraint: String, change: () -> Unit): String {
        val failure = assertThrows(DataIntegrityViolationException::class.java) { change() }
        val reason = failure.mostSpecificCause.message.orEmpty()
        assertTrue(""""$constraint"""" in reason || reason.startsWith("ERROR: $constraint"), reason)
        return reason
    }

    private fun insertTrack(track: Row, lines: List<Row>) = transactions.executeWithoutResult {
        insert("narration_tracks", track)
        lines.forEach { insert("narration_track_lines", it) }
    }

    private fun insert(table: String, row: Row) {
        val values = row.keys.joinToString { if (it == "entries") "CAST(? AS jsonb)" else "?" }
        jdbc.sql("INSERT INTO $table (${row.keys.joinToString()}) VALUES ($values)").params(row.values.toList()).update()
    }

    private fun channelWithVoice(): UUID = UUID.randomUUID().also {
        insert("channels", mapOf("id" to it, "slug" to randomSlug(), "locale" to "ko-KR", "zone_id" to "Asia/Seoul"))
        jdbc.addMember(it, owner, "OWNER")
        insert("channel_production_settings", mapOf("channel_id" to it, "version" to 2, "voice_id" to VOICE))
    }

    private fun scenesOf(revision: RevisionSummary): List<UUID> =
        jdbc.sql("SELECT id FROM scenes WHERE revision_id = ? ORDER BY seq").param(revision.id)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) }.list()

    private fun dictionaryRow(channel: UUID): Row = mapOf(
        "channel_id" to channel, "version" to 1, "entries" to """[{"written":"API","spoken":"에이피아이"}]""",
        "created_by" to owner.id, "trace_id" to "trace",
    )

    private fun lineRow(text: String = "안녕하세요", length: Pair<String, Any?> = "duration_ms" to 700): Row = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to mine.channel, "line_key" to randomHash(), "voice_id" to VOICE,
        "provider" to "FAKE", "model" to "fake-speech-1", "source_mode" to "MOCK", "commercial_use" to false,
        "spoken_text" to text, "character_count" to text.codePointCount(0, text.length), "asset_id" to wav(length), length,
    )

    /** 700ms 짜리 가짜 음성 파일의 행. */
    private fun wav(vararg changes: Pair<String, Any?>, channel: UUID = mine.channel): UUID = UUID.randomUUID().also {
        insert(
            "assets",
            mapOf(
                "id" to it, "channel_id" to channel, "kind" to "AUDIO", "media_type" to "audio/wav",
                "object_key" to "channels/$channel/assets/$it/original.wav", "sha256" to "a".repeat(64), "size_bytes" to 1L,
                "duration_ms" to 700, "source_mode" to "MOCK", "rights_status" to "NOT_PUBLISHABLE", "status" to "READY",
                "expires_at" to OffsetDateTime.now().plusDays(1), "ready_at" to OffsetDateTime.now(),
            ) + changes,
        )
    }

    private fun randomHash() = stableHash("${UUID.randomUUID()}")
}
