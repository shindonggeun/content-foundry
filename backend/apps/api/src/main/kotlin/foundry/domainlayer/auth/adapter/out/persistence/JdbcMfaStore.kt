package foundry.domainlayer.auth.adapter.out.persistence

import foundry.domainlayer.auth.application.port.out.LockedMfa
import foundry.domainlayer.auth.application.port.out.MfaRecord
import foundry.domainlayer.auth.application.port.out.MfaStore
import foundry.global.persistence.instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `user_mfa`, `mfa_recovery_codes` */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
class JdbcMfaStore(private val jdbc: JdbcClient) : MfaStore {
    /** READ COMMITTED 라서 문장을 나눠야 기다리는 동안 커밋된 행이 보인다. JOIN 하면 잠그기 전의 행을 읽는다. */
    override fun lock(userId: UUID): LockedMfa {
        val now = jdbc.sql("SELECT now() AS now FROM users WHERE id = :userId FOR NO KEY UPDATE")
            .param("userId", userId)
            .query { rs, _ -> rs.instant("now") }
            .single()
        val record = jdbc
            .sql(
                """
                SELECT enabled_at IS NOT NULL AS enabled, updated_at, key_id, secret_ciphertext, last_used_step
                FROM user_mfa WHERE user_id = :userId
                """,
            )
            .param("userId", userId)
            .query { rs, _ ->
                MfaRecord(
                    enabled = rs.getBoolean("enabled"),
                    updatedAt = rs.instant("updated_at"),
                    keyId = rs.getString("key_id"),
                    sealedSecret = rs.getBytes("secret_ciphertext"),
                    lastUsedStep = rs.getLong("last_used_step"),
                )
            }
            .optional().getOrNull()
        return LockedMfa(now, record)
    }

    override fun savePending(userId: UUID, keyId: String, sealedSecret: ByteArray): Boolean = jdbc
        .sql(
            """
            INSERT INTO user_mfa AS m (user_id, key_id, secret_ciphertext) VALUES (:userId, :keyId, :sealedSecret)
            ON CONFLICT (user_id) DO UPDATE
            SET key_id = EXCLUDED.key_id, secret_ciphertext = EXCLUDED.secret_ciphertext, last_used_step = 0,
                updated_at = now()
            WHERE m.enabled_at IS NULL
            """,
        )
        .param("userId", userId)
        .param("keyId", keyId)
        .param("sealedSecret", sealedSecret)
        .update() == 1

    override fun enable(userId: UUID, step: Long): Boolean = jdbc
        .sql(
            """
            UPDATE user_mfa SET enabled_at = now(), last_used_step = :step, updated_at = now()
            WHERE user_id = :userId AND enabled_at IS NULL
            """,
        )
        .param("userId", userId)
        .param("step", step)
        .update() == 1

    override fun advanceStep(userId: UUID, step: Long): Boolean = jdbc
        .sql(
            """
            UPDATE user_mfa SET last_used_step = :step, updated_at = now()
            WHERE user_id = :userId AND enabled_at IS NOT NULL AND last_used_step < :step
            """,
        )
        .param("userId", userId)
        .param("step", step)
        .update() == 1

    override fun useRecoveryCode(userId: UUID, codeHash: String): Boolean = jdbc
        .sql(
            """
            UPDATE mfa_recovery_codes SET used_at = now()
            WHERE user_id = :userId AND code_hash = :codeHash AND used_at IS NULL
            """,
        )
        .param("userId", userId)
        .param("codeHash", codeHash)
        .update() == 1

    override fun replaceRecoveryCodes(userId: UUID, codeHashes: List<String>) {
        jdbc.sql("DELETE FROM mfa_recovery_codes WHERE user_id = :userId").param("userId", userId).update()
        codeHashes.forEach {
            jdbc.sql("INSERT INTO mfa_recovery_codes (user_id, code_hash) VALUES (:userId, :codeHash)")
                .param("userId", userId)
                .param("codeHash", it)
                .update()
        }
    }

    override fun delete(userId: UUID) {
        jdbc.sql("DELETE FROM user_mfa WHERE user_id = :userId").param("userId", userId).update()
    }
}
