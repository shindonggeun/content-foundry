package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.adapter.out.persistence.USAGE_BY_KIND_SQL
import foundry.domainlayer.asset.adapter.out.persistence.findReadySql
import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimRef
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.discovery.application.port.out.ClaimEvidenceAsset
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.global.hash.sha256Hex
import foundry.support.AppNarration
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.addAsset
import foundry.support.addMember
import foundry.support.addRender
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.audioTrack
import foundry.support.cleared
import foundry.support.confirmRights
import foundry.support.createAudioTrack
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.request
import foundry.support.trackId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID

/** 채널의 파일 목록과 용량. 저장소를 끈 서버에서 돈다. */
@PostgresApiTest
class AssetLibraryPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val assets: AssetStore,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
) {
    private lateinit var owner: Actor
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    @BeforeEach
    fun createChannel() {
        val user = jdbc.addUser(passwords, admin = true)
        owner = Actor(user.id, user.loginId, admin = false)
        session = user.openSession(port)
        channel = newChannel(port, session)
    }

    @Test
    fun `only finished files of the channel are listed and counted`() {
        assertEquals(usage(), usageBody())
        val ids = addFiles(2, AssetKind.IMAGE) + addFiles(1, AssetKind.VIDEO, readyAt = "now() - interval '1 day'")
        listOf("PENDING", "EXPIRED").forEach { jdbc.addAsset(channel, status = it) }
        addFiles(1, AssetKind.IMAGE, channel = newChannel(port, session))

        val items = list()["items"].values()
        assertEquals(ids, items.map { it["assetId"].asString() })
        assertEquals(ids.map { body("/api/v1/assets/$it", "Asset") }, items)
        // 스키마는 더 있는 필드를 막지 않는다
        assertTrue(items.none { it.has("objectKey") || it.has("tempKey") })
        assertEquals(usage(AssetKind.IMAGE to listOf(1, 1), AssetKind.VIDEO to listOf(1)), usageBody())
    }

    @Test
    fun `usage adds sizes beyond the int range`() {
        val largest = 5_368_709_120
        addFiles(3, AssetKind.VIDEO, size = largest)
        addFiles(1, AssetKind.CAPTION, size = 7)
        assertEquals(usage(AssetKind.VIDEO to List(3) { largest }, AssetKind.CAPTION to listOf(7)), usageBody())
    }

    @Test
    fun `filters hold across pages`() {
        val clearedImages = addFiles(3, AssetKind.IMAGE, RightsStatus.CLEARED)
        val otherImages = addFiles(3, AssetKind.IMAGE, RightsStatus.REVIEW_REQUIRED)
        val clearedAudio = addFiles(3, AssetKind.AUDIO, RightsStatus.CLEARED)
        val expected = mapOf(
            "kind=IMAGE" to clearedImages + otherImages,
            "rightsStatus=CLEARED" to clearedImages + clearedAudio,
            "kind=IMAGE&rightsStatus=CLEARED" to clearedImages,
            "kind=CAPTION" to emptyList(),
        )
        expected.forEach { (query, ids) ->
            val pages = pages("limit=2&$query").map { it.ids() }
            // 나누어떨어져도 빈 쪽이 더 나오지 않는다
            assertEquals(ids.chunked(2).map { it.size }.ifEmpty { listOf(0) }, pages.map { it.size }, query)
            val seen = pages.flatten()
            assertEquals(ids.sorted(), seen.sorted(), query)
            assertEquals(seen, list("?$query").ids())
        }
    }

    @Test
    fun `content filter lists distinct ready videos from all revisions and combines with other filters`() {
        val script = ReviewedScript(beans, owner, channel)
        val other = ReviewedScript(beans, owner, channel)
        val abroad = newChannel(port, session)
        val foreign = ReviewedScript(beans, owner, abroad)
        val cleared = addFiles(2, AssetKind.VIDEO, RightsStatus.CLEARED, durationMs = 10000)
        val review = addFiles(1, AssetKind.VIDEO, readyAt = "now() - interval '1 day'", durationMs = 10000).single()
        val unrelated = addFiles(1, AssetKind.VIDEO, RightsStatus.CLEARED, durationMs = 10000).single()
        val unused = addFiles(1, AssetKind.IMAGE).single()
        val outside = addFiles(1, AssetKind.VIDEO, channel = abroad, durationMs = 10000).single()
        listOf("PENDING", "EXPIRED").forEach { jdbc.addAsset(channel, status = it) }

        // 첫 대본 두 장면이 같은 파일을 쓰고, 다음 대본은 두 파일을 따로 쓴다.
        linkScenes(script.edit().id, cleared.first())
        linkScenes(script.edit().id, cleared.last(), review)
        linkScenes(other.edit().id, unrelated)
        linkScenes(foreign.edit().id, outside)

        val filter = "contentId=${script.content}"
        assertEquals(cleared + review, list("?$filter").ids())
        assertEquals(listOf(cleared, listOf(review)), pages("limit=2&$filter").map { it.ids() })
        val combined = "$filter&kind=VIDEO&rightsStatus=CLEARED"
        assertEquals(cleared.chunked(1), pages("limit=1&$combined").map { it.ids() })
        assertTrue(list("?$filter&kind=IMAGE").ids().isEmpty())
        assertEquals(listOf(unrelated), list("?contentId=${other.content}").ids())
        val empty = ReviewedScript(beans, owner, channel)
        listOf(empty.content, foreign.content, UUID.randomUUID()).forEach { id ->
            val page = list("?contentId=$id")
            assertTrue(page.ids().isEmpty())
            assertTrue(page["nextCursor"].isNull)
        }
        assertEquals((cleared + review + unrelated + unused).sorted(), list().ids().sorted())
    }

    @Test
    fun `production outputs belong to their content and do not pull in unrelated files`() {
        val reviewed = ReviewedProduction(beans, owner, channel)
        val production = reviewed.start()
        val generated = reviewed.generate(production, reviewed.scenes.first())
        addFiles(1, AssetKind.VIDEO)
        val result = jdbc.addRender(reviewed, production)
        val expected = reviewed.clips + generated + result.assetId
        assertEquals(expected.map { it.toString() }.sorted(), list("?contentId=${reviewed.content}").ids().sorted())
    }

    @Test
    fun `only planned music and its rights evidence are linked`() {
        val script = ReviewedScript(beans, owner, channel)
        val revision = script.edit()
        val music = jdbc.addAsset(channel)
        val track = createAudioTrack(port, session, channel, music).audioTrack(201).trackId
        val evidence = jdbc.addAsset(channel, kind = "IMAGE")
        confirmRights(port, session, track, cleared(evidence)).audioTrack(201)
        val filter = "?contentId=${script.content}"
        assertTrue(list(filter).ids().isEmpty())
        val plan = UUID.randomUUID()
        transactions.executeWithoutResult {
            jdbc.sql(
                """
                INSERT INTO sound_plans (id, channel_id, content_id, revision_id, plan_no, input_hash, item_count)
                VALUES (?, ?, ?, ?, 1, repeat('a', 64), 1)
                """,
            ).params(plan, channel, script.content, revision.id).update()
            jdbc.sql(
                """
                INSERT INTO sound_plan_items (plan_id, channel_id, seq, role, track_id, start_ms, gain_db)
                VALUES (?, ?, 0, 'MUSIC', ?, 0, -12)
                """,
            ).params(plan, channel, track).update()
        }
        assertEquals(listOf("$music", "$evidence").sorted(), list(filter).ids().sorted())
    }

    @Test
    fun `only narration lines in the script track are returned`() {
        val narration = AppNarration(beans, owner, channel)
        val reviewed = ReviewedProduction(beans, owner, channel, voiceChecked = false)
        val voices = narration.speak(narration.plan(reviewed.revision.id))
        jdbc.addAsset(channel)
        assertTrue(voices.isNotEmpty())
        assertEquals(
            voices.distinct().map { it.toString() }.sorted(),
            list("?contentId=${reviewed.content}&kind=AUDIO").ids().sorted(),
        )
    }

    @Test
    fun `claim evidence is included only after the script links the claim`() {
        val script = ReviewedScript(beans, owner, channel)
        script.edit()
        val sourceVersion = UUID.randomUUID()
        val url = "https://example.org/report"
        val body = "합성 원문"
        jdbc.sql(
            """
            INSERT INTO web_page_versions
                (id, channel_id, url, url_hash, version_no, content_hash, provider, media_type, body, truncated)
            VALUES (?, ?, ?, ?, 1, ?, 'HTTP', 'text/plain', ?, false)
            """,
        ).params(sourceVersion, channel, url, sha256Hex(url.toByteArray()), sha256Hex(body.toByteArray()), body).update()
        val subject = ClaimSubject(UUID.randomUUID(), 1, "시험 주장", "시험 범위", ClaimType.FACT)
        val source = ClaimEvidence(sourceVersion, "첫 문단", EvidenceRelation.SUPPORTS, url)
        val pack = ClaimPack(ResearchRevision(channel, script.topic, 1), listOf(Claim(subject, listOf(source))))
        val image = jdbc.addAsset(channel, kind = "IMAGE")
        val link = ClaimEvidenceAsset(UUID.randomUUID(), 1, 1, image)
        transactions.executeWithoutResult {
            beans.getBean(ClaimPackWriter::class.java).save(pack, emptyList(), listOf(link))
        }
        val filter = "?contentId=${script.content}"
        assertTrue(list(filter).ids().isEmpty())
        script.link(ClaimEntry(ClaimPlace(ClaimTarget.TITLE), ClaimRef(subject.claimId, subject.version)))
        assertEquals(listOf("$image"), list(filter).ids())
    }

    private fun linkScenes(revision: UUID, first: String, second: String = first) {
        val inserted = jdbc.sql(
            """
            INSERT INTO scene_videos (scene_id, channel_id, asset_id, tool, visible_watermark, width, height, duration_ms)
            SELECT id, channel_id, CASE WHEN seq = 1 THEN ? ELSE ? END, 'MUSE', false, 720, 1280, 10000
            FROM scenes WHERE revision_id = ?
            """,
        ).params(UUID.fromString(first), UUID.fromString(second), revision).update()
        assertEquals(2, inserted)
    }

    /** 확정한 시각이 같은 파일이 쪽의 경계에 걸리고, 읽는 도중 새 파일이 확정된다. */
    @Test
    fun `files present at the start appear once while others are finished`() {
        val same = addFiles(3, readyAt = "timestamptz '2026-01-02T00:00:00.123456Z'")
        val older = addFiles(2, readyAt = "timestamptz '2026-01-01T00:00:00Z' - n * interval '1 microsecond'")
        // 어느 파일보다 먼저 접수했다
        val waiting = jdbc.addAsset(channel, status = "PENDING")
        jdbc.sql("UPDATE assets SET created_at = '2025-01-01T00:00:00Z' WHERE id = ?").param(waiting).update()

        lateinit var added: List<String>
        val pages = pages("limit=2") {
            assertTrue(assets.markReady(waiting))
            added = addFiles(1, readyAt = "now()") + "$waiting"
        }.map { it.ids() }
        assertEquals(listOf(2, 2, 1), pages.map { it.size })
        val seen = pages.flatten()
        // UUID.compareTo 는 부호 있는 비교라 PostgreSQL 의 순서와 다르다
        assertEquals(same.sortedDescending() + older, seen)
        assertEquals(added + seen, list().ids())
    }

    @Test
    fun `malformed queries are refused`() {
        val id = UUID.randomUUID()
        val queries = mapOf(
            "contentId" to listOf("", "invalid", "1-2-3-4-5", "$id&contentId=$id"),
            "kind" to listOf("", "image", "MUSIC", "IMAGE&kind=VIDEO"),
            "rightsStatus" to listOf("", "cleared", "EXPIRED"),
            "cursor" to listOf("", "1", "$id", "-1_$id", "1_${"-".repeat(36)}", "1234567890123456789_$id"),
            "limit" to listOf("", "0", "101", "a"),
        )
        queries.forEach { (name, values) ->
            values.forEach {
                assertError(400, "VALIDATION_FAILED", get("/api/v1/channels/$channel/assets?$name=$it"), name)
            }
        }
        PATHS.forEach { assertError(400, "VALIDATION_FAILED", get("/api/v1/channels/x/$it"), "channelId") }
    }

    /** ADR-020 */
    @Test
    fun `every member reads and others see a missing channel`() {
        addFiles(1)
        val (viewer, stranger) = jdbc.addUser(passwords) to jdbc.addUser(passwords, admin = true)
        jdbc.addMember(channel, viewer, "VIEWER")
        val (viewing, strange) = viewer.openSession(port) to stranger.openSession(port)

        PATHS.forEach { assertEquals(200, get("/api/v1/channels/$channel/$it", viewing).statusCode()) }
        val refused = listOf(channel, UUID.randomUUID()).flatMap { id ->
            PATHS.map { get("/api/v1/channels/$id/$it", strange) }
        }
        refused.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)
    }

    @Test
    fun `list and usage read the channel index`() {
        for (channel in listOf(channel, newChannel(port, session))) {
            AssetKind.entries.forEach { kind ->
                RightsStatus.entries.forEach { addFiles(400, kind, it, channel = channel) }
            }
        }
        // 인덱스만 읽으려면 VACUUM 이 남기는 visibility map 이 있어야 한다
        jdbc.sql("VACUUM ANALYZE assets").update()

        val filters = listOf(
            null to null,
            AssetKind.IMAGE to null,
            null to RightsStatus.CLEARED,
            AssetKind.IMAGE to RightsStatus.CLEARED,
        )
        filters.forEach { (kind, rights) ->
            val plan = explain(
                findReadySql(kind, rights),
                "channelId" to channel, "kind" to kind?.name, "rightsStatus" to rights?.name,
                "afterReadyAt" to OffsetDateTime.now(), "afterId" to UUID.randomUUID(), "limit" to 21,
            )
            assertTrue("Index Scan using assets_channel_ready_idx" in plan && "Sort" !in plan, plan)
            val condition = plan.lines().single { "Index Cond" in it }
            assertEquals(kind != null, "kind" in condition, plan)
            assertEquals(rights != null, "rights_status" in condition, plan)
        }
        val plan = explain(USAGE_BY_KIND_SQL, "channelId" to channel)
        assertTrue("Index Only Scan using assets_channel_ready_idx" in plan, plan)
    }

    /** 확정한 파일 [count] 개. 앞의 것이 더 최근이고, 접수는 확정보다 1분 이르다. [readyAt] 은 `n` 번째 파일의 SQL 이다. */
    private fun addFiles(
        count: Int,
        kind: AssetKind = AssetKind.IMAGE,
        rights: RightsStatus = RightsStatus.REVIEW_REQUIRED,
        size: Long = 1,
        readyAt: String = "now() - n * interval '1 second'",
        channel: UUID = this.channel,
        durationMs: Int = 1000,
    ): List<String> {
        val mediaType = when (kind) {
            AssetKind.IMAGE -> "image/png"
            AssetKind.VIDEO -> "video/mp4"
            AssetKind.AUDIO -> "audio/mpeg"
            AssetKind.CAPTION -> "text/vtt"
        }
        val ids = List(count) { UUID.randomUUID() }
        jdbc.sql(
            """
            INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                                rights_status, status, expires_at, ready_at, created_at)
            SELECT id, c, :kind, :mediaType, 'channels/' || c || '/assets/' || id || '/original.bin', repeat('a', 64),
                   :size, :durationMs, 'MANUAL_IMPORT', :rights, 'READY', $readyAt + interval '1 day', $readyAt,
                   $readyAt - interval '1 minute'
            FROM unnest(:ids) WITH ORDINALITY AS file (id, n), CAST(:channel AS uuid) AS c
            """,
        )
            .param("kind", kind.name).param("mediaType", mediaType).param("size", size).param("rights", rights.name)
            .param("durationMs", durationMs)
            .param("ids", ids.toTypedArray()).param("channel", channel).update()
        return ids.map { "$it" }
    }

    private fun explain(sql: String, vararg params: Pair<String, Any?>): String =
        jdbc.sql("EXPLAIN $sql").params(params.toMap()).query(String::class.java).list().joinToString("\n")

    /** 끝까지 읽는다. 첫 쪽을 읽은 뒤 [afterFirst] 를 한 번 부른다. */
    private fun pages(query: String, afterFirst: () -> Unit = {}): List<JsonNode> {
        val first = list("?$query")
        afterFirst()
        return generateSequence(first) { page ->
            page["nextCursor"].takeUnless { it.isNull }?.let { list("?$query&cursor=${it.asString()}") }
        }.toList()
    }

    private fun list(query: String = "") = body("/api/v1/channels/$channel/assets$query", "AssetPage")

    private fun usageBody() = body("/api/v1/channels/$channel/storage-usage", "StorageUsage")

    /** 종류마다 파일 크기를 적으면 나와야 하는 본문. */
    private fun usage(vararg sizes: Pair<AssetKind, List<Long>>): JsonNode {
        val byKind = AssetKind.entries.map { kind ->
            val files = sizes.toMap()[kind].orEmpty()
            """{"kind": "$kind", "fileCount": ${files.size}, "totalBytes": ${files.sum()}}"""
        }
        val all = sizes.flatMap { it.second }
        return Contracts.json.readTree("""{"fileCount": ${all.size}, "totalBytes": ${all.sum()}, "byKind": $byKind}""")
    }

    private fun body(path: String, schema: String): JsonNode {
        val response = get(path)
        assertEquals(200, response.statusCode(), response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), body))
        return body
    }

    private fun get(path: String, session: TestSession = this.session) = request(port, "GET", path, *session.headers)

    private fun JsonNode.ids() = this["items"].values().map { it["assetId"].asString() }

    private companion object {
        val PATHS = listOf("assets", "storage-usage")
    }
}
