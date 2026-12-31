package foundry.domainlayer.speech.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.speech.domain.model.PronunciationEntry
import foundry.domainlayer.speech.domain.model.SpeechSegment
import foundry.global.error.VersionConflictException
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.addUser
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.randomSlug
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 채널별 발음 사전의 버전. DB 제약은 [NarrationTablesPostgresTest] 가 본다. */
@PostgresApiTest
class PronunciationDictionaryPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val dictionaries: PronunciationDictionaryService,
) {
    private lateinit var user: UUID
    private lateinit var channel: UUID

    private val api = listOf(PronunciationEntry("Kafka", "카프카"), PronunciationEntry("API", "에이피아이"))
    private val edited = listOf(PronunciationEntry("API", "에이피"))

    @BeforeEach
    fun createChannel() {
        user = jdbc.addUser(passwords).id
        channel = newChannel()
    }

    @Test
    fun `saving adds a version and keeps the earlier ones`() {
        assertNull(dictionaries.findLatest(channel))
        assertEquals(1, save(0, api).version)
        assertEquals(2, save(1, edited).version)
        // 같은 내용도, 항목을 모두 지운 것도 새 버전이다
        assertEquals(3, save(2, edited).version)
        assertEquals(4, save(3, emptyList()).version)

        assertEquals(4 to emptyList<PronunciationEntry>(), dictionaries.findLatest(channel)?.let { it.version to it.dictionary.entries })
        val first = checkNotNull(dictionaries.find(channel, 1))
        assertEquals(api, first.dictionary.entries)
        assertEquals("에이피아이", first.dictionary.applyTo(SpeechSegment(1, "API")).spokenText)
        assertEquals(edited, dictionaries.find(channel, 2)?.dictionary?.entries)
        listOf(0, 5).forEach { assertNull(dictionaries.find(channel, it)) }
        assertEquals(4, jdbc.count("pronunciation_dictionaries WHERE channel_id = ? AND created_by = ? AND trace_id = 'trace'", channel, user))
    }

    @Test
    fun `a save based on another version conflicts`() {
        assertConflict(1)
        save(0, api)
        listOf(-1, 0, 2).forEach(::assertConflict)
        assertEquals(1, versions())
    }

    @Test
    fun `one of several concurrent saves wins`() {
        save(0, api)
        val answers = concurrently(3) { index -> runCatching { save(1, listOf(PronunciationEntry("API", "읽기 $index"))) } }
        assertEquals(2, answers.count { it.exceptionOrNull() is VersionConflictException })
        val winner = answers.single { it.isSuccess }.getOrThrow()
        assertEquals(2 to winner.dictionary.entries, dictionaries.findLatest(channel)?.let { it.version to it.dictionary.entries })
        assertEquals(2, versions())
    }

    /** 순서를 고정한다: 현재 버전을 읽은 뒤 같은 버전을 쓰는 다른 트랜잭션을 만나면 그 결과를 따른다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `save waits for the transaction that writes the same version`(commits: Boolean) {
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.executeUpdate(insertFirst("[]")) }
            val saved = CompletableFuture.supplyAsync { runCatching { save(0, api) } }
            await().atMost(Duration.ofSeconds(20)).until { holder.blocksAnother() }
            assertFalse(saved.isDone)

            if (commits) holder.commit() else holder.rollback()
            val result = saved.get(20, TimeUnit.SECONDS)
            assertEquals(if (commits) null else 1, result.getOrNull()?.version)
            assertEquals(commits, result.exceptionOrNull() is VersionConflictException)
        }
        assertEquals(1, versions())
    }

    @Test
    fun `channels number their versions separately`() {
        val other = newChannel()
        save(0, api)
        assertNull(dictionaries.find(other, 1))
        assertEquals(1, save(0, edited, other).version)
        assertEquals(api, dictionaries.findLatest(channel)?.dictionary?.entries)
        assertEquals(edited, dictionaries.findLatest(other)?.dictionary?.entries)
    }

    @Test
    fun `entries that break the dictionary rules are not stored`() {
        val decomposed = "\u1100\u1161"
        val bad = listOf(" ", "가\n나", decomposed, "가".repeat(1001))
            .flatMap { listOf(PronunciationEntry(it, "읽기"), PronunciationEntry("표기", it)) }.map(::listOf) +
            // 표기가 같으면 읽기가 같아도 받지 않는다
            listOf(listOf(api[1], edited[0]), listOf(api[1], api[1]), entries(501))
        bad.forEach { assertThrows(IllegalArgumentException::class.java, { save(0, it) }, it.first().toString()) }
        assertEquals(0, versions())
        assertEquals(entries(500), save(0, entries(500)).dictionary.entries)
        assertEquals(entries(500), dictionaries.findLatest(channel)?.dictionary?.entries)
    }

    /** 앱을 거치지 않고 넣은 사전으로 읽지 않는다. 행은 고칠 수 없으므로 새 버전을 저장해 벗어난다. */
    @ParameterizedTest
    @ValueSource(strings = ["""{"written":"API","spoken":"에이피"},{"written":"API","spoken":"에이"}""", """{"written":"API","spoken":" "}"""])
    fun `stored entries are checked again when read`(entries: String) {
        jdbc.sql(insertFirst("[$entries]")).update()
        assertThrows(IllegalArgumentException::class.java) { dictionaries.findLatest(channel) }
        assertEquals(2, save(1, api).version)
        assertEquals(api, dictionaries.findLatest(channel)?.dictionary?.entries)
    }

    private fun insertFirst(entries: String) = """
        INSERT INTO pronunciation_dictionaries (channel_id, version, entries, created_by, trace_id)
        VALUES ('$channel', 1, '$entries', '$user', 'other')
    """

    private fun save(expected: Int, entries: List<PronunciationEntry>, channel: UUID = this.channel) =
        dictionaries.save(channel, expected, entries, user, "trace")

    private fun assertConflict(expected: Int) {
        assertThrows(VersionConflictException::class.java) { save(expected, edited) }
    }

    private fun versions() = jdbc.count("pronunciation_dictionaries WHERE channel_id = ?", channel)

    private fun entries(size: Int) = List(size) { PronunciationEntry("표기 $it", "읽기 $it") }

    private fun newChannel(): UUID = UUID.randomUUID().also {
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')")
            .params(it, randomSlug()).update()
    }
}
