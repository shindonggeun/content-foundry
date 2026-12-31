package foundry.domainlayer.asset.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.support.AssetClient
import foundry.support.Contracts
import foundry.support.StorageApiTest
import foundry.support.StorageProbe
import foundry.support.TestFile
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addAsset
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.audioTrack
import foundry.support.count
import foundry.support.createAudioTrack
import foundry.support.music
import foundry.support.newChannel
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.util.UUID

@StorageApiTest
@TestPropertySource(properties = ["foundry.storage.final-delete-enabled=true"])
class AssetDeletionPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val service: AssetDeletionService,
    private val storage: StorageProbe,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
    }

    @Test
    fun `delete hides the upload and records audit immediately even when the object cleanup fails`() {
        val client = AssetClient(port, session)
        val id = client.imported(channel, TestFile.png())
        val key = FinalKey(channel, id, "png")
        assertTrue(storage.real.exists(key))
        val result = delete(id)
        assertEquals(204, result.statusCode(), result.body())
        assertError(404, "RESOURCE_NOT_FOUND", client.get(id))
        assertError(404, "RESOURCE_NOT_FOUND", delete(id))
        val usage = request(port, "GET", "/api/v1/channels/$channel/storage-usage", *session.headers)
        assertEquals(200, usage.statusCode(), usage.body())
        assertEquals(0L, Contracts.json.readTree(usage.body())["totalBytes"].asLong())
        assertEquals(1, jdbc.count("audit_log WHERE actor_id = ? AND entity_id = ? AND action = 'ASSET_DELETED'", owner.id, id))
        assertEquals(1, jdbc.count("asset_deletions WHERE asset_id = ? AND purged_at IS NULL AND purge_after > now()", id))
        assertTrue(storage.real.exists(key))

        makeDue(id)
        val unavailable = object : ObjectStorage by storage.real {
            override fun deleteFinal(key: FinalKey) {
                throw StorageUnavailableException("test unavailable")
            }
        }
        storage.during(unavailable) { service.purge() }
        assertTrue(storage.real.exists(key))
        assertEquals(1, jdbc.count("asset_deletions WHERE asset_id = ? AND purged_at IS NULL AND purge_after > now()", id))

        makeDue(id)
        service.purge()
        service.purge()
        assertFalse(storage.real.exists(key))
        assertEquals(1, jdbc.count("asset_deletions WHERE asset_id = ? AND purged_at IS NOT NULL", id))
    }

    @Test
    fun `editor and outsider cannot delete and audio references are reported to the owner`() {
        val asset = jdbc.addAsset(channel)
        val editor = jdbc.addUser(passwords)
        jdbc.addMember(channel, editor, "EDITOR")
        assertError(403, "CHANNEL_ACCESS_DENIED", delete(asset, editor.openSession(port)))
        val outsider = jdbc.addUser(passwords)
        assertError(404, "RESOURCE_NOT_FOUND", delete(asset, outsider.openSession(port)))

        createAudioTrack(port, session, channel, asset, music()).audioTrack(201)
        assertError(409, "ASSET_STATE_CONFLICT", delete(asset), "/references/MUSIC")
        assertEquals(1, jdbc.count("assets WHERE id = ?", asset))
        assertEquals(0, jdbc.count("asset_deletions WHERE asset_id = ?", asset))
    }

    @Test
    fun `pending uploads and app generated files are not deleted by this endpoint`() {
        val pending = jdbc.addAsset(channel, status = "PENDING")
        val generated = jdbc.addAsset(channel, sourceMode = "LOCAL")
        for (id in listOf(pending, generated)) {
            assertError(409, "ASSET_STATE_CONFLICT", delete(id))
            assertEquals(1, jdbc.count("assets WHERE id = ?", id))
            assertEquals(0, jdbc.count("asset_deletions WHERE asset_id = ?", id))
        }
    }

    private fun makeDue(id: UUID) {
        jdbc.sql("UPDATE asset_deletions SET purge_after = now() WHERE asset_id = ?").param(id).update()
    }

    private fun delete(id: UUID, caller: TestSession = session) =
        request(port, "DELETE", "/api/v1/assets/$id", *caller.headers)
}
