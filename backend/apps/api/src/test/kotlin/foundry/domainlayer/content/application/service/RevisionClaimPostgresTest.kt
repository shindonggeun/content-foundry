package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.port.out.ArchiveStore
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.RevisionClaimStore
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimLinks
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimRef
import foundry.domainlayer.content.domain.model.ClaimSet
import foundry.domainlayer.content.domain.model.ClaimSetOrigin
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.NoClaimReason
import foundry.domainlayer.content.domain.model.claimLinksHash
import foundry.global.hash.stableHash
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestPostgres
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.randomSlug
import foundry.support.sampleDraft
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private typealias Row = Map<String, Any?>

/** P2-46: V34 의 연결 묶음. 저장소로 쓰고 읽고, 앱이 만들지 않는 행도 거절하는지 SQL 로 확인한다. */
@PostgresApiTest
class RevisionClaimPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val contents: ContentStore,
    private val archives: ArchiveStore,
    private val store: RevisionClaimStore,
    private val transactions: TransactionTemplate,
    private val beans: BeanFactory,
    passwords: PasswordHasher,
) {
    private val owner = jdbc.addUser(passwords)
    private val mine = Script()

    /** 장면 둘짜리 대본과, 주장 둘을 봉인한 첫 조사 회차. */
    private inner class Script(val channel: UUID = newChannel()) {
        val reviewed = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), channel)
        val content = reviewed.content
        val topic: UUID = jdbc.sql("SELECT topic_id FROM contents WHERE id = ?").param(content).query(UUID::class.java).single()
        val revision = reviewed.edit().id
        val claims = List(2) { ClaimRef(UUID.randomUUID(), 1) }.also { savePack(channel, topic, 1, it) }

        fun links(vararg entries: ClaimEntry) = ClaimLinks(topic, 1, entries.toList())

        fun save(links: ClaimLinks, origin: ClaimSetOrigin = ClaimSetOrigin.LINKED): ClaimSet = transactions.execute {
            store.append(checkNotNull(contents.lock(channel, content)), links, origin, owner.id, "trace")
        }

        /** 첫 장면의 내레이션을 첫 주장에 잇는 묶음과 그 행. */
        fun set(): Row = mapOf(
            "revision_id" to revision, "set_no" to 1, "channel_id" to channel, "content_id" to content, "topic_id" to topic,
            "research_revision" to 1, "entry_count" to 1, "links_hash" to stableHash("a"), "origin" to "LINKED",
            "created_by" to owner.id, "trace_id" to "trace",
        )

        fun entry(): Row = set().filterKeys { it in setOf("revision_id", "set_no", "channel_id", "topic_id", "research_revision") } +
            mapOf("entry_no" to 1, "target" to "NARRATION", "scene_seq" to 1, "claim_id" to claims[0].claimId, "claim_version" to 1)
    }

    @Test
    fun `the last set of a revision is read back in place order`() {
        assertNull(store.findLatest(mine.channel, mine.revision))
        val links = mine.links(
            ClaimEntry(ClaimPlace(ClaimTarget.CAPTION, 2), NoClaimReason.DIRECTION),
            ClaimEntry(ClaimPlace(ClaimTarget.NARRATION, 1), mine.claims[1]),
            ClaimEntry(ClaimPlace(ClaimTarget.NARRATION, 1), mine.claims[0]),
            ClaimEntry(ClaimPlace(ClaimTarget.TITLE), NoClaimReason.QUESTION),
        )
        assertEquals(1, mine.save(links, ClaimSetOrigin.CARRIED).setNo)
        val stored = checkNotNull(store.findLatest(mine.channel, mine.revision))
        assertEquals(1 to ClaimSetOrigin.CARRIED, stored.setNo to stored.origin)
        assertEquals(mine.topic to 1, stored.links.topicId to stored.links.researchRevision)
        assertEquals(links.entries, stored.links.entries)
        val hash = jdbc.sql("SELECT links_hash FROM revision_claim_sets WHERE revision_id = ?").param(mine.revision)
        assertEquals(claimLinksHash(stored.links), hash.query(String::class.java).single())

        // 연결을 모두 지우는 것도 새 묶음이고 앞의 묶음은 남는다
        assertEquals(2, mine.save(mine.links()).setNo)
        assertEquals(2 to emptyList<ClaimEntry>(), store.findLatest(mine.channel, mine.revision)?.let { it.setNo to it.links.entries })
        assertEquals(4, jdbc.count("revision_claims WHERE revision_id = ?", mine.revision))
        assertNull(store.findLatest(Script().channel, mine.revision))

        // 새 revision 은 번호를 처음부터 센다. 이어 주는 것은 저장소가 하지 않는다
        val next = mine.reviewed.edit().id
        assertNull(store.findLatest(mine.channel, next))
        assertEquals(1, mine.save(links).setNo)
    }

    /** 한 revision 이 가질 수 있는 가장 큰 묶음. 묶는 값의 수가 드라이버의 상한(65,535) 안이다. */
    @Test
    fun `the largest set fits`() {
        val scene = sampleDraft.scenes[0]
        val claims = List(10) { ClaimRef(UUID.randomUUID(), 1) }.also { savePack(mine.channel, mine.topic, 2, it) }
        mine.reviewed.edit(sampleDraft.copy(scenes = List(60) { scene }))
        val places = listOf(ClaimPlace(ClaimTarget.TITLE)) +
            (1..60).flatMap { listOf(ClaimPlace(ClaimTarget.NARRATION, it), ClaimPlace(ClaimTarget.CAPTION, it)) }
        val links = ClaimLinks(mine.topic, 2, places.flatMap { place -> claims.map { ClaimEntry(place, it) } })
        mine.save(links)
        assertEquals(1210, jdbc.count("revision_claims WHERE channel_id = ?", mine.channel))
    }

    @Test
    fun `a set pins a sealed research revision of the topic`() {
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("revision_claim_sets_$constraint") { insertSet(mine.set() + changes, mine.entry() + changes) }
        refused("research_fk", "research_revision" to 2)
        // 같은 채널의 다른 주제와 다른 채널의 주제
        listOf(Script(mine.channel), Script()).forEach { refused("content_fk", "topic_id" to it.topic) }
        assertRejected("revision_claim_sets_research_fk") {
            transactions.executeWithoutResult {
                val open = mapOf("channel_id" to mine.channel, "topic_id" to mine.topic, "research_revision" to 2)
                insert("claim_packs", open)
                insert("revision_claim_sets", mine.set() + open + ("entry_count" to 0))
            }
        }
        refused("entry_count", "entry_count" to -1)
        refused("entry_count", "entry_count" to 1211)
        refused("hash_format", "links_hash" to "A".repeat(64))
        refused("origin", "origin" to "MODEL")
        assertNothingStored()
    }

    @Test
    fun `sets follow each other on the current revision`() {
        fun refused(constraint: String, set: Row) =
            assertRejected("revision_claim_sets_$constraint") { insert("revision_claim_sets", set + ("entry_count" to 0)) }
        val current = mine.reviewed.edit().id
        val foreign = Script()
        val answers = listOf(
            mine.set(),
            mine.set() + ("content_id" to foreign.content) + ("revision_id" to foreign.revision),
            mine.set() + ("content_id" to UUID.randomUUID()),
            mine.set() + ("revision_id" to foreign.revision),
        ).map { refused("on_current", it) }
        assertEquals(1, answers.toSet().size, "지난 revision, 다른 채널의 콘텐츠, 없는 콘텐츠의 답이 같다")

        val first = mine.set() + ("revision_id" to current) + ("entry_count" to 0)
        listOf(0, 2, null).forEach { refused("in_order", first + ("set_no" to it)) }
        insert("revision_claim_sets", first)
        listOf(1, 3).forEach { refused("in_order", first + ("set_no" to it)) }
        refused("carried_first", first + mapOf("set_no" to 2, "origin" to "CARRIED"))
        insert("revision_claim_sets", first + ("set_no" to 2))
    }

    @Test
    fun `links name phrases of the script and claims of the pinned research`() {
        savePack(mine.channel, mine.topic, 2, listOf(mine.claims[0].copy(version = 2)))
        val foreign = Script()
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("revision_claims_$constraint") { insertSet(mine.set(), mine.entry() + changes) }
        // 다른 회차에만 있는 버전, 다른 채널의 주장, 없는 주장
        refused("claim_fk", "claim_version" to 2)
        listOf(foreign.claims[0].claimId, UUID.randomUUID()).forEach { refused("claim_fk", "claim_id" to it) }
        refused("set_fk", "research_revision" to 2, "claim_version" to 2)
        refused("set_fk", "channel_id" to foreign.channel, "topic_id" to foreign.topic, "claim_id" to foreign.claims[0].claimId)
        listOf(0, 3).forEach { refused("scene_fk", "scene_seq" to it) }
        refused("place", "target" to "TITLE")
        refused("place", "scene_seq" to null)
        refused("target", "target" to "IMAGE")
        val none = arrayOf<Pair<String, Any?>>("claim_id" to null, "claim_version" to null)
        refused("mark", *none)
        refused("mark", "claim_version" to null)
        refused("mark", "claim_id" to null)
        refused("mark", "no_claim_reason" to "OPINION")
        refused("reason", *none, "no_claim_reason" to "OTHER")
        assertNothingStored()
    }

    @Test
    fun `a phrase has different claims or one reason for none`() {
        val claim = mine.entry()
        val reason = claim + mapOf("claim_id" to null, "claim_version" to null, "no_claim_reason" to "OPINION")
        fun save(vararg entries: Row) = insertSet(
            mine.set() + ("entry_count" to entries.size),
            *entries.mapIndexed { index, entry -> entry + ("entry_no" to index + 1) }.toTypedArray(),
        )
        assertRejected("revision_claims_phrase_claim_key") { save(claim, claim) }
        assertRejected("revision_claims_phrase_claim_key") { save(reason, reason + ("no_claim_reason" to "QUESTION")) }
        assertRejected("revision_claim_sets_one_answer") { save(claim, reason) }
        val title = arrayOf("target" to "TITLE", "scene_seq" to null)
        assertRejected("revision_claims_phrase_claim_key") { save(reason + title, reason + title) }
        assertRejected("revision_claim_sets_one_answer") { save(claim + title, reason + title) }
        assertNothingStored()
        save(claim, claim + ("claim_id" to mine.claims[1].claimId), reason + ("target" to "CAPTION"), reason + title)
    }

    @Test
    fun `a phrase has at most ten claims`() {
        val claims = List(11) { ClaimRef(UUID.randomUUID(), 1) }.also { savePack(mine.channel, mine.topic, 2, it) }
        fun save(count: Int) = mine.save(
            ClaimLinks(mine.topic, 2, claims.take(count).map { ClaimEntry(ClaimPlace(ClaimTarget.TITLE), it) }),
        )
        assertRejected("revision_claim_sets_phrase_limit") { save(11) }
        assertNothingStored()
        save(10)
    }

    @Test
    fun `a set commits only with all its links and none can join later`() {
        val set = mine.set() + ("entry_count" to 2)
        val entries = listOf(1, 2).map { mine.entry() + ("entry_no" to it) + ("scene_seq" to it) }
        listOf(emptyList(), entries.take(1), entries.drop(1)).forEach {
            assertRejected("revision_claim_sets_complete") { insertSet(set, *it.toTypedArray()) }
        }
        assertRejected("revision_claims_entry_no") { insertSet(set, entries[0] + ("entry_no" to 0)) }
        assertNothingStored()

        val extra = mine.entry() + ("target" to "CAPTION")
        fun join(no: Int) = insert("revision_claims", extra + ("entry_no" to no))
        transactions.executeWithoutResult {
            insert("revision_claim_sets", set)
            insert("revision_claims", entries[0])
            // 아직 커밋하지 않은 묶음의 빈자리를 다른 연결이 채우려 한다
            CompletableFuture.runAsync { assertRejected("revision_claims_fit_set") { join(2) } }.get(20, TimeUnit.SECONDS)
            insert("revision_claims", entries[1])
        }
        listOf(1, 2).forEach { assertRejected("revision_claims_pkey") { join(it) } }
        assertRejected("revision_claims_fit_set") { join(3) }
        assertRejected("revision_claims_fit_set") { insert("revision_claims", extra + ("set_no" to 2)) }

        // 0건인 묶음에도 끼워 넣지 못한다
        insert("revision_claim_sets", mine.set() + mapOf("set_no" to 2, "entry_count" to 0))
        assertRejected("revision_claims_fit_set") { insert("revision_claims", extra + ("set_no" to 2)) }
        assertEquals(2, jdbc.count("revision_claims WHERE channel_id = ?", mine.channel))
    }

    @Test
    fun `links never change`() {
        insertSet(mine.set(), mine.entry())
        mapOf("revision_claim_sets" to "origin = 'CARRIED'", "revision_claims" to "scene_seq = 2").forEach { (table, change) ->
            listOf("UPDATE $table SET $change WHERE channel_id = ?", "DELETE FROM $table WHERE channel_id = ?").forEach {
                assertRejected("append-only table: $table") { jdbc.sql(it).param(mine.channel).update() }
            }
            assertRejected("append-only table: $table") { jdbc.sql("TRUNCATE $table CASCADE").update() }
        }
    }

    @Test
    fun `an archived content or channel takes no links`() {
        listOf("contents" to mine.content, "channels" to mine.channel).forEach { (table, id) ->
            jdbc.sql("UPDATE $table SET archived_at = now() WHERE id = ?").param(id).update()
            val failure = assertThrows(RuntimeException::class.java) { mine.save(mine.links()) }
            assertTrue(archives.isArchivedWrite(failure), "$table: $failure")
            jdbc.sql("UPDATE $table SET archived_at = NULL WHERE id = ?").param(id).update()
        }
        assertNothingStored()
        assertEquals(1, mine.save(mine.links()).setNo)
    }

    /** contents 를 잠그지 않고 쓰는 코드가 생겨도, 커밋하는 편집을 기다렸다가 바뀐 현재 revision 으로 판단한다. */
    @Test
    fun `a set waits for an edit and an edit waits for a set`() {
        val next = mine.reviewed.edit().id
        val move = "UPDATE contents SET current_revision_id = ? WHERE id = '${mine.content}'"
        jdbc.sql(move).param(mine.revision).update()
        val empty = mine.set() + ("entry_count" to 0)
        holding("UPDATE contents SET current_revision_id = '$next' WHERE id = '${mine.content}'") {
            assertRejected("revision_claim_sets_on_current") { insert("revision_claim_sets", empty) }
        }
        assertNothingStored()

        val columns = empty.keys.joinToString()
        val values = (empty + ("revision_id" to next)).values.joinToString { "'$it'" }
        holding("INSERT INTO revision_claim_sets ($columns) VALUES ($values)") {
            assertEquals(1, jdbc.sql(move).param(mine.revision).update())
            assertEquals(1, jdbc.count("revision_claim_sets WHERE revision_id = ?", next), "기다린 뒤라 묶음이 보인다")
        }
    }

    @Test
    fun `sets saved at once are numbered one after another`() {
        assertEquals(setOf(1, 2, 3, 4), concurrently(4) { mine.save(mine.links()).setNo }.toSet())
        // 잠그지 않으면 같은 번호 가운데 하나만 남는다
        val fifth = mine.set() + mapOf("set_no" to 5, "entry_count" to 0)
        val refusals = concurrently(4) {
            runCatching { insert("revision_claim_sets", fifth) }.exceptionOrNull()
                ?.let { (it as DataIntegrityViolationException).mostSpecificCause.message.orEmpty() }
        }.filterNotNull()
        assertEquals(3, refusals.size)
        assertTrue(refusals.all { "revision_claim_sets_pkey" in it || "revision_claim_sets_in_order" in it }, "$refusals")
        assertEquals(5, jdbc.count("revision_claim_sets WHERE revision_id = ?", mine.revision))
    }

    /** 다른 콘텐츠의 revision 은 트리거가 먼저 거절해 FK 가 보이지 않는다. 트리거를 끈 트랜잭션에서 확인하고 되돌린다. */
    @Test
    fun `the revision belongs to the content without the trigger`() {
        val sibling = Script(mine.channel)
        assertRejected("revision_claim_sets_revision_fk") {
            transactions.executeWithoutResult {
                jdbc.sql("ALTER TABLE revision_claim_sets DISABLE TRIGGER revision_claim_sets_start").update()
                insert("revision_claim_sets", mine.set() + ("revision_id" to sibling.revision) + ("entry_count" to 0))
            }
        }
    }

    private fun assertNothingStored() =
        listOf("revision_claim_sets", "revision_claims").forEach { assertEquals(0, jdbc.count("$it WHERE channel_id = ?", mine.channel)) }

    /** [sql] 을 커밋하지 않은 동안 [blocked] 를 시작하고, 기다리는 것을 본 뒤 커밋한다. */
    private fun holding(sql: String, blocked: () -> Unit) = TestPostgres.connect().use { holder ->
        holder.autoCommit = false
        holder.createStatement().use { it.executeUpdate(sql) }
        val waiting = CompletableFuture.runAsync(blocked)
        await().atMost(Duration.ofSeconds(20)).until { holder.blocksAnother() }
        holder.commit()
        waiting.get(20, TimeUnit.SECONDS)
    }

    /** 의도한 제약이 거절했는지 이름으로 확인하고 그 답을 돌려준다. */
    private fun assertRejected(constraint: String, change: () -> Unit): String {
        val failure = assertThrows(DataIntegrityViolationException::class.java) { change() }
        val reason = failure.mostSpecificCause.message.orEmpty()
        assertTrue(""""$constraint"""" in reason || reason.startsWith("ERROR: $constraint"), reason)
        return reason
    }

    private fun insertSet(set: Row, vararg entries: Row) = transactions.executeWithoutResult {
        // 두 표에 같은 변경을 넘기는 검사를 위해 그 표에 있는 열만 쓴다
        insert("revision_claim_sets", set.filterKeys { it in mine.set() })
        entries.forEach { entry -> insert("revision_claims", entry.filterKeys { it in mine.entry() || it == "no_claim_reason" }) }
    }

    private fun insert(table: String, row: Row) {
        jdbc.sql("INSERT INTO $table (${row.keys.joinToString()}) VALUES (${row.keys.joinToString { "?" }})")
            .params(row.values.toList()).update()
    }

    private fun newChannel(): UUID = UUID.randomUUID().also {
        insert("channels", mapOf("id" to it, "slug" to randomSlug(), "locale" to "ko-KR", "zone_id" to "Asia/Seoul"))
        jdbc.addMember(it, owner, "OWNER")
    }

    /** 근거 없는 주장만 담아 봉인한 조사 회차. 연결은 주장의 판정을 보지 않는다. */
    private fun savePack(channel: UUID, topic: UUID, researchRevision: Int, claims: List<ClaimRef>) =
        transactions.executeWithoutResult {
            val pack = mapOf("channel_id" to channel, "topic_id" to topic, "research_revision" to researchRevision)
            insert("claim_packs", pack)
            claims.forEachIndexed { index, claim ->
                insert(
                    "claim_pack_claims",
                    pack + mapOf(
                        "claim_position" to index + 1, "claim_id" to claim.claimId, "claim_version" to claim.version,
                        "statement" to "주장 $index", "scope" to "범위", "claim_type" to "FACT",
                    ),
                )
            }
            insert("claim_pack_seals", pack)
        }
}
