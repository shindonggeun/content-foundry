package foundry.support

import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.ProviderConnection
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Instant
import java.util.UUID

/** 메모리에 둔 연결 상태. 조건부 갱신은 `JdbcConnectionStore` 와 같고, SQL 은 PostgreSQL 테스트가 본다. */
class FakeConnectionStore : ConnectionStore {
    @Volatile
    private var row: ProviderConnection? = null

    @Volatile
    var ownerActive = true

    /** 이 메서드 이름의 호출을 DB 장애처럼 실패시킨다. */
    @Volatile
    var failing: String? = null

    override fun find(): ProviderConnection? {
        failIf("find")
        return row?.copy()
    }

    @Synchronized
    override fun connect(connectionId: UUID, userId: UUID) {
        failIf("connect")
        row = ProviderConnection(
            connectionId, ConnectionStatus.CONNECTED, userId, ownerActive, Instant.now(),
            lastRefreshedAt = null, scheduledUseConsentedAt = null, remoteRevocation = null,
        )
    }

    override fun markRefreshed(connectionId: UUID) {
        change("markRefreshed", connectionId, { it.connected }) { it.copy(lastRefreshedAt = Instant.now()) }
    }

    override fun requireRelogin(connectionId: UUID) {
        change("requireRelogin", connectionId, { it.connected }) {
            it.copy(status = ConnectionStatus.RELOGIN_REQUIRED, scheduledUseConsentedAt = null)
        }
    }

    override fun disconnect(connectionId: UUID, revocation: RemoteRevocation): Boolean {
        val confirmed = revocation == RemoteRevocation.CONFIRMED
        return change(
            "disconnect", connectionId,
            { it.status != ConnectionStatus.DISCONNECTED || (confirmed && it.remoteRevocation == RemoteRevocation.UNCONFIRMED) },
        ) { it.copy(status = ConnectionStatus.DISCONNECTED, scheduledUseConsentedAt = null, remoteRevocation = revocation) }
    }

    override fun consentToScheduledUse(connectionId: UUID): Boolean =
        change("consentToScheduledUse", connectionId, { it.connected && it.scheduledUseConsentedAt == null }) {
            it.copy(scheduledUseConsentedAt = Instant.now())
        }

    override fun withdrawScheduledUse(connectionId: UUID): Boolean =
        change("withdrawScheduledUse", connectionId, { it.scheduledUseConsentedAt != null }) { it.copy(scheduledUseConsentedAt = null) }

    fun clear() {
        row = null
    }

    @Synchronized
    private fun change(
        name: String,
        connectionId: UUID,
        condition: (ProviderConnection) -> Boolean,
        update: (ProviderConnection) -> ProviderConnection,
    ): Boolean {
        failIf(name)
        val current = row?.takeIf { it.connectionId == connectionId && condition(it) } ?: return false
        row = update(current)
        return true
    }

    private fun failIf(name: String) {
        if (failing == name) throw DataAccessResourceFailureException("테스트 장애")
    }

    private val ProviderConnection.connected get() = status == ConnectionStatus.CONNECTED

    private fun ProviderConnection.copy(
        status: ConnectionStatus = this.status,
        lastRefreshedAt: Instant? = this.lastRefreshedAt,
        scheduledUseConsentedAt: Instant? = this.scheduledUseConsentedAt,
        remoteRevocation: RemoteRevocation? = this.remoteRevocation,
    ) = ProviderConnection(
        connectionId, status, connectedBy, this@FakeConnectionStore.ownerActive, connectedAt,
        lastRefreshedAt, scheduledUseConsentedAt, remoteRevocation,
    )
}
