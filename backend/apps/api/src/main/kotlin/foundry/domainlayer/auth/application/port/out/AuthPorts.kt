package foundry.domainlayer.auth.application.port.out

import foundry.domainlayer.auth.domain.model.Actor
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 접속한 기기. [address] 는 IPv4 이거나 IPv6 의 /64 대역이고 시도 제한도 이 값으로 센다. */
class ClientInfo(val address: String, val userAgent: String?)

class User(
    val id: UUID,
    val loginId: String,
    val passwordHash: String,
    val admin: Boolean,
    val enabled: Boolean,
)

class ActiveSession(
    val sessionId: UUID,
    val actor: Actor,
    val expiresAt: Instant,
    val mfaEnrolled: Boolean,
    val mfaVerifiedAt: Instant?,
)

/** 기기 목록의 한 줄. */
class DeviceSession(
    val sessionId: UUID,
    val createdAt: Instant,
    val expiresAt: Instant,
    val mfaVerified: Boolean,
    val userAgent: String?,
    val clientAddress: String?,
)

interface UserStore {
    fun findByLoginId(loginId: String): User?

    /** 이미 있는 로그인 ID 면 아무것도 바꾸지 않고 false. */
    fun insertAdmin(loginId: String, passwordHash: String): Boolean

    /** 확인한 비밀번호 해시와 활성 상태가 그대로면 트랜잭션이 끝날 때까지 사용자 행을 잠근다. */
    fun lockWithPassword(user: User): Boolean

    /** [lockWithPassword] 로 잠근 사용자의 해시를 바꾼다. */
    fun updatePassword(userId: UUID, passwordHash: String)
}

/** 토큰 원문은 받지 않는다. 만료 시각은 DB 시각으로 정하고 판정한다. 끝난 세션은 만료되거나 폐기된 세션이다. */
interface SessionStore {
    fun create(userId: UUID, tokenHash: String, ttl: Duration, client: ClientInfo)

    /** 끝난 세션, 비활성 사용자의 세션은 null. */
    fun findActive(tokenHash: String): ActiveSession?

    /** 최근에 로그인한 50개. */
    fun listActive(userId: UUID): List<DeviceSession>

    /** 다른 사용자의 세션, 없는 세션, 끝난 세션은 false. */
    fun revokeById(userId: UUID, sessionId: UUID): Boolean

    fun revokeOthers(userId: UUID, keep: UUID)

    fun isActive(sessionId: UUID): Boolean

    /** 토큰을 바꾸면서 지금 2단계 인증을 확인한 세션으로 만든다. 끝났거나 토큰이 이미 바뀐 세션은 false. */
    fun promote(sessionId: UUID, oldHash: String, newHash: String): Boolean

    /** ID 와 토큰만 바꾸고 DB 시각을 돌려준다. 끝났거나 토큰이 이미 바뀐 세션이면 null. */
    fun rotate(sessionId: UUID, oldHash: String, newId: UUID, newHash: String): Instant?

    fun clearVerified(userId: UUID)

    /** 유효한 세션이고, 사용자의 TOTP 가 켜져 있고, [window] 안에 확인했는지 한 번에 본다. */
    fun verifiedWithin(sessionId: UUID, window: Duration): Boolean
}

/** [enabled] 가 false 면 등록 대기이고, 그때 [updatedAt] 은 등록을 시작한 시각이다. */
class MfaRecord(
    val enabled: Boolean,
    val updatedAt: Instant,
    val keyId: String,
    val sealedSecret: ByteArray,
    val lastUsedStep: Long,
)

/** [now] 는 DB 시각이다. 같은 트랜잭션에서 적는 확인 시각과 같다. */
class LockedMfa(val now: Instant, val record: MfaRecord?)

/** 사용자의 TOTP 와 복구 코드. 트랜잭션 안에서 [lock] 을 먼저 부른다. */
interface MfaStore {
    /** 같은 사용자의 등록, 확인, 해제를 한 번에 하나씩만 진행시킨다. */
    fun lock(userId: UUID): LockedMfa

    /** 등록 대기로 저장한다. 앞의 대기는 덮어쓰고, 이미 켜져 있으면 false. */
    fun savePending(userId: UUID, keyId: String, sealedSecret: ByteArray): Boolean

    /** 이미 켜져 있으면 false. */
    fun enable(userId: UUID, step: Long): Boolean

    /** 이미 받은 단계이거나 그 앞이면 false. */
    fun advanceStep(userId: UUID, step: Long): Boolean

    /** 모르는 코드나 이미 쓴 코드면 false. */
    fun useRecoveryCode(userId: UUID, codeHash: String): Boolean

    fun replaceRecoveryCodes(userId: UUID, codeHashes: List<String>)

    /** 복구 코드도 함께 지운다. */
    fun delete(userId: UUID)
}

enum class ThrottleScope { ACCOUNT, ADDRESS, MFA }

/** 시도 횟수. 뒤따르는 작업이 실패해도 남아야 하므로 트랜잭션 밖에서만 부르고, 호출마다 바로 커밋한다. */
interface ThrottleStore {
    /**
     * 시도를 하나 세고, [delays] 의 n번째 값(초)만큼 다음 시도를 막는다. 표를 넘으면 마지막 값을 쓴다.
     * 막혀 있으면 세지 않고 남은 시간을 돌려준다. 통과면 null.
     */
    fun reserve(scope: ThrottleScope, keyHash: String, delays: List<Int>): Duration?

    fun reset(scope: ThrottleScope, keyHash: String)

    /** 센 것 하나를 되돌리고 차단을 푼다. */
    fun refund(scope: ThrottleScope, keyHash: String)

    /** 창이 지난 행을 지운다. */
    fun purge(): Int
}

interface PasswordHasher {
    fun hash(password: String): String

    fun matches(password: String, hash: String): Boolean
}

/** 비밀값의 암호화. [aad] 가 다르면 풀리지 않아 다른 사용자의 행에 옮겨 붙일 수 없다. */
interface SecretCipher {
    /** 지금 키의 식별자. 키를 설정하지 않았으면 null. */
    val keyId: String?

    fun seal(plain: ByteArray, aad: String): ByteArray

    /** 키가 없거나 [keyId] 와 다르면 예외를 던진다. */
    fun open(keyId: String, sealed: ByteArray, aad: String): ByteArray
}
