package foundry.domainlayer.connection.adapter.out.persistence

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.connection.application.port.out.NewYouTubeAttempt
import foundry.domainlayer.connection.application.port.out.NewYouTubeConnection
import foundry.domainlayer.connection.application.port.out.YouTubeConnectionStore
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.domainlayer.connection.domain.model.SealedSecret
import foundry.domainlayer.connection.domain.model.YouTubeChannel
import foundry.domainlayer.connection.domain.model.YouTubeChannelInUseException
import foundry.domainlayer.connection.domain.model.YouTubeConnection
import foundry.domainlayer.connection.domain.model.YouTubeConnectionStatus
import foundry.global.hash.sha256Hex
import foundry.support.PostgresApiTest
import foundry.support.addUser
import foundry.support.concurrently
import foundry.support.count
import foundry.support.randomSlug
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.util.UUID

/** 한 번만 쓰는 승인과 연결의 조건부 갱신을 실제 PostgreSQL 에서 본다. */
@PostgresApiTest
class JdbcYouTubeConnectionStorePostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val store: YouTubeConnectionStore,
    passwords: PasswordHasher,
) {
    private val user = jdbc.addUser(passwords).id
    private val session = UUID.randomUUID()

    @Test
    fun `attempt is used once even when it arrives eight times at once`() {
        val attempt = attempt(channel())
        store.startAttempt(attempt, LIFETIME)
        val used = concurrently(8) { store.useAttempt(attempt.stateHash, user, session) }.filterNotNull().single()
        assertEquals(listOf(attempt.id, attempt.channelId, attempt.verifier.keyId), listOf(used.id, used.channelId, used.verifier.keyId))
        assertArrayEquals(attempt.verifier.bytes, used.verifier.bytes)
        assertNull(store.useAttempt(attempt.stateHash, user, session))
    }

    @Test
    fun `attempt belongs to its session and expires`() {
        val attempt = attempt(channel())
        store.startAttempt(attempt, LIFETIME)
        assertNull(store.useAttempt(attempt.stateHash, UUID.randomUUID(), session))
        assertNull(store.useAttempt(attempt.stateHash, user, UUID.randomUUID()))
        assertNull(store.useAttempt(sha256Hex("other".toByteArray()), user, session))
        jdbc.sql("UPDATE youtube_oauth_attempts SET created_at = now() - INTERVAL '11 minutes', expires_at = now() WHERE id = ?")
            .param(attempt.id).update()
        assertNull(store.useAttempt(attempt.stateHash, user, session))
        assertEquals(1, jdbc.count("youtube_oauth_attempts WHERE id = ? AND consumed_at IS NULL", attempt.id))
    }

    @Test
    fun `starting again replaces only the same user's attempt on the channel`() {
        val channel = channel()
        val (first, second, other) = listOf(attempt(channel), attempt(channel), attempt(channel()))
        listOf(first, other, second).forEach { store.startAttempt(it, LIFETIME) }
        assertNull(store.useAttempt(first.stateHash, user, session))
        assertNotNull(store.useAttempt(second.stateHash, user, session))
        assertNotNull(store.useAttempt(other.stateHash, user, session))

        jdbc.sql("UPDATE youtube_oauth_attempts SET created_at = now() - INTERVAL '3 days', expires_at = now() - INTERVAL '2 days' WHERE id = ?")
            .param(other.id).update()
        store.startAttempt(attempt(channel), LIFETIME)
        assertEquals(0, jdbc.count("youtube_oauth_attempts WHERE id = ?", other.id))
    }

    @Test
    fun `connection moves only from the state it was read in`() {
        val channel = channel()
        assertNull(store.find(channel))
        val first = connection(channel).also { assertTrue(store.saveAuthorized(it)) }
        assertState(channel, first, YouTubeConnectionStatus.PENDING)
        assertArrayEquals(first.refreshToken.bytes, store.findRefreshToken(first.connectionId)!!.bytes)

        assertFalse(store.confirm(channel, UUID.randomUUID(), first.youtubeChannel.id, user))
        assertFalse(store.confirm(channel, first.connectionId, youtubeId(), user))
        assertFalse(store.confirm(channel(), first.connectionId, first.youtubeChannel.id, user))
        assertFalse(store.confirmRevocation(first.connectionId), "해제하지 않았다")
        assertTrue(store.confirm(channel, first.connectionId, first.youtubeChannel.id, user))
        assertFalse(store.confirm(channel, first.connectionId, first.youtubeChannel.id, user))
        assertState(channel, first, YouTubeConnectionStatus.CONNECTED).let {
            assertNotNull(it.confirmedAt)
            assertEquals(first.youtubeChannel.id, it.lastConfirmedChannelId)
        }

        // 확인한 연결은 새 승인으로 덮지 않는다
        assertFalse(store.saveAuthorized(connection(channel)))
        assertState(channel, first, YouTubeConnectionStatus.CONNECTED)

        store.disconnect(first.connectionId)
        assertState(channel, first, YouTubeConnectionStatus.DISCONNECTED).let { assertEquals(RemoteRevocation.UNCONFIRMED, it.remoteRevocation) }
        assertNull(store.findRefreshToken(first.connectionId))
        assertTrue(store.confirmRevocation(first.connectionId))
        assertFalse(store.confirmRevocation(first.connectionId))
        store.disconnect(first.connectionId)
        assertEquals(RemoteRevocation.CONFIRMED, store.find(channel)!!.remoteRevocation, "확인한 결과를 되돌리지 않는다")
    }

    @Test
    fun `token changes only while it is the one that was read`() {
        val channel = channel()
        val saved = connection(channel).also(store::saveAuthorized)
        val (first, second) = List(2) { SealedSecret(KEY_ID, "token-${UUID.randomUUID()}".toByteArray()) }
        fun changes(read: SealedSecret) = listOf(
            store.replaceRefreshToken(saved.connectionId, read, second), store.requireReconnect(saved.connectionId, read),
        )
        assertEquals(listOf(false, false), changes(saved.refreshToken), "확인하기 전에는 갱신하지 않는다")
        store.confirm(channel, saved.connectionId, saved.youtubeChannel.id, user)
        assertTrue(store.replaceRefreshToken(saved.connectionId, saved.refreshToken, first))
        assertEquals(listOf(false, false), changes(saved.refreshToken))
        assertArrayEquals(first.bytes, store.findRefreshToken(saved.connectionId)!!.bytes)

        assertTrue(store.requireReconnect(saved.connectionId, first))
        assertState(channel, saved, YouTubeConnectionStatus.RECONNECT_REQUIRED)
        assertNull(store.findRefreshToken(saved.connectionId))
        assertEquals(listOf(false, false), changes(first))
    }

    @Test
    fun `new authorization remembers which channel was confirmed before`() {
        val channel = channel()
        val first = connection(channel).also(store::saveAuthorized)
        store.confirm(channel, first.connectionId, first.youtubeChannel.id, user)
        store.disconnect(first.connectionId)

        val second = connection(channel).also { assertTrue(store.saveAuthorized(it)) }
        assertState(channel, second, YouTubeConnectionStatus.PENDING).let {
            assertEquals(first.youtubeChannel.id, it.replacedChannelId)
            assertEquals(listOf(null, null), listOf(it.confirmedAt, it.remoteRevocation))
        }
        // 확인하지 않은 승인은 앞의 승인을 덮어도 된다. 같은 채널로 돌아왔으면 알릴 것이 없다
        val back = connection(channel, first.youtubeChannel.id).also { assertTrue(store.saveAuthorized(it)) }
        assertNull(assertState(channel, back, YouTubeConnectionStatus.PENDING).replacedChannelId)
        assertFalse(store.confirm(channel, second.connectionId, second.youtubeChannel.id, user))
        assertNull(store.findRefreshToken(second.connectionId))
    }

    @Test
    fun `one youtube channel serves one content channel`() {
        val (channel, other) = channel() to channel()
        val first = connection(channel).also(store::saveAuthorized)
        val same = connection(other, first.youtubeChannel.id)
        val refused = assertThrows(YouTubeChannelInUseException::class.java) { store.saveAuthorized(same) }
        assertNull(refused.cause)
        assertNull(store.find(other))
        store.disconnect(first.connectionId)
        assertTrue(store.saveAuthorized(same))
    }

    @Test
    fun `archived channel is refused`() {
        val channel = channel()
        store.requireActive(channel)
        jdbc.sql("UPDATE channels SET archived_at = now() WHERE id = ?").param(channel).update()
        assertThrows(DataAccessException::class.java) { store.requireActive(channel) }
    }

    private fun assertState(channel: UUID, saved: NewYouTubeConnection, status: YouTubeConnectionStatus): YouTubeConnection {
        val found = store.find(channel)!!
        assertEquals(
            listOf(saved.connectionId, status, saved.youtubeChannel.id, saved.youtubeChannel.title),
            listOf(found.connectionId, found.status, found.channel.id, found.channel.title),
        )
        return found
    }

    private fun channel(): UUID = UUID.randomUUID().also {
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')").params(it, randomSlug()).update()
    }

    private fun attempt(channel: UUID) = UUID.randomUUID().let {
        NewYouTubeAttempt(it, sha256Hex("$it".toByteArray()), channel, user, session, SealedSecret(KEY_ID, "verifier-$it".toByteArray()))
    }

    private fun connection(channel: UUID, youtube: String = youtubeId()) = UUID.randomUUID().let {
        val token = SealedSecret(KEY_ID, "token-$it".toByteArray())
        NewYouTubeConnection(it, channel, user, YouTubeChannel(youtube, "채널 $it"), setOf("b", "a"), token)
    }

    private fun youtubeId() = "UC" + UUID.randomUUID().toString().replace("-", "").take(22)

    private companion object {
        const val KEY_ID = "0123456789abcdef"
        val LIFETIME: Duration = Duration.ofMinutes(10)
    }
}
