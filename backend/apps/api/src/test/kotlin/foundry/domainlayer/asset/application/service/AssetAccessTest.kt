package foundry.domainlayer.asset.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.AssetClient
import foundry.support.PostgresApiTest
import foundry.support.StorageApiTest
import foundry.support.TestFile
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.asset
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.header
import foundry.support.newChannel
import foundry.support.randomKey
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.net.http.HttpResponse
import java.util.UUID

/** P3-04. 다른 채널의 파일은 있는지도 알 수 없다(ADR-020). */
@StorageApiTest
class AssetAccessTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var owner: TestUser
    private lateinit var api: AssetClient
    private lateinit var channel: UUID
    private val file = TestFile.png()

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        api = AssetClient(port, owner.openSession(port))
        channel = newChannel(port, api.session)
    }

    @Test
    fun `files of another channel look like missing ones`() {
        val stranger = jdbc.addUser(passwords, admin = true)
        val theirs = AssetClient(port, stranger.openSession(port))
        newChannel(port, theirs.session)
        val (pending, uploaded, ready) =
            Triple(api.created(channel, file), api.uploaded(channel, file), api.imported(channel, file))

        val refused = listOf(channel, UUID.randomUUID()).map { theirs.create(it, file) } +
            listOf(pending, uploaded, ready, UUID.randomUUID()).flatMap {
                listOf(theirs.get(it), theirs.put(it, file.bytes), theirs.complete(it), theirs.contentText(it))
            }
        refused.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)
        // 헤더로도 구분할 수 없다
        assertEquals(1, refused.map { it.headerNames() }.toSet().size)

        val heads = listOf(ready, UUID.randomUUID()).map { theirs.content(it, "Range", "bytes=0-1", method = "HEAD") }
        assertEquals(listOf(404, 404), heads.map { it.statusCode() })
        assertEquals(1, heads.map { it.headerNames() to it.header("Content-Length") }.toSet().size)

        assertEquals(0, jdbc.count("idempotent_requests WHERE actor_id = ? AND operation LIKE '%Asset%'", stranger.id))
        assertEquals("PENDING", api.get(uploaded).asset(200)["status"].asString())
    }

    @Test
    fun `viewer reads but does not import`() {
        val (uploaded, ready) = api.uploaded(channel, file) to api.imported(channel, file)
        val member = jdbc.addUser(passwords)
        jdbc.addMember(channel, member, "VIEWER")
        val viewer = AssetClient(port, member.openSession(port))

        viewer.get(uploaded).asset(200)
        assertArrayEquals(file.bytes, viewer.content(ready).body())
        listOf(uploaded, ready).forEach {
            assertError(403, "CHANNEL_ACCESS_DENIED", viewer.put(it, file.bytes))
            assertError(403, "CHANNEL_ACCESS_DENIED", viewer.complete(it))
        }
        assertError(403, "CHANNEL_ACCESS_DENIED", viewer.create(channel, file))

        val editor = jdbc.addUser(passwords)
        jdbc.addMember(channel, editor, "EDITOR")
        AssetClient(port, editor.openSession(port)).imported(channel, file)
    }

    /** 저장된 응답이 있어도 권한을 먼저 본다. */
    @Test
    fun `lost membership hides stored responses and files`() {
        val (createKey, completeKey) = randomKey() to randomKey()
        val id = UUID.fromString(api.create(channel, file, createKey).asset(201)["assetId"].asString())
        api.put(id, file.bytes)
        api.complete(id, completeKey).asset(200)
        fun again() = listOf(api.create(channel, file, createKey), api.complete(id, completeKey))

        jdbc.sql("UPDATE channel_members SET role = 'VIEWER' WHERE channel_id = ? AND user_id = ?")
            .params(channel, owner.id).update()
        again().forEach { assertError(403, "CHANNEL_ACCESS_DENIED", it) }
        jdbc.sql("DELETE FROM channel_members WHERE channel_id = ? AND user_id = ?").params(channel, owner.id).update()
        (again() + api.get(id) + api.contentText(id)).forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
    }

    /** 값이 요청마다 다른 헤더는 이름만 비교한다. */
    private fun HttpResponse<*>.headerNames() = headers().map().keys
}

/** 저장소를 설정하지 않은 서버. 파일을 옮기는 요청만 503 이고, 권한은 그보다 먼저 본다. */
@PostgresApiTest
class AssetStorageOffTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    @Test
    fun `members see that storage is off and others see nothing`() {
        val file = TestFile.png()
        val (member, stranger) = List(2) { AssetClient(port, jdbc.addUser(passwords, admin = true).openSession(port)) }
        val channel = newChannel(port, member.session)
        val (uploaded, ready) = insertAsset(channel, file, "PENDING") to insertAsset(channel, file, "READY")
        fun requests(client: AssetClient) = listOf(
            client.create(channel, file), client.put(uploaded, file.bytes), client.complete(uploaded), client.contentText(ready),
        )

        requests(member).forEach {
            assertError(503, "STORAGE_UNAVAILABLE", it)
            assertEquals("5", it.header("Retry-After"))
        }
        requests(stranger).forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(2, jdbc.count("assets WHERE channel_id = ?", channel))
        member.get(uploaded).asset(200)
        // 이미 확정한 파일은 저장소 없이 답한다
        assertEquals("READY", member.complete(ready).asset(200)["status"].asString())
    }

    private fun insertAsset(channel: UUID, file: TestFile, status: String): UUID = UUID.randomUUID().also {
        jdbc.sql(
            """
            INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, source_mode,
                                rights_status, status, temp_key, expires_at, ready_at)
            VALUES (?, ?, 'IMAGE', 'image/png', ?, ?, ?, 'MANUAL_IMPORT', 'REVIEW_REQUIRED', ?, ?,
                    now() + interval '1 day', CASE WHEN ? = 'READY' THEN now() END)
            """,
        ).params(
            it, channel, "channels/$channel/assets/$it/original.png", file.sha256, file.bytes.size, status,
            "uploads/$channel/$it/${UUID.randomUUID()}", status,
        ).update()
    }
}
