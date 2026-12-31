package foundry.support

import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder

/** BCrypt 가 받는 가장 작은 비용. 운영은 10 이고 `BcryptPasswordHasherTest` 가 확인한다. */
private val fastBcrypt = BCryptPasswordEncoder(4)

/**
 * 시험 사용자의 비밀번호 해시. 비용은 해시에 적혀 있어 로그인의 비교도 빨라진다. 비교하는 코드는 운영과 같다.
 * 운영의 비용으로는 사용자를 만들고 로그인하는 데만 API 시험 CPU 시간의 대부분이 든다.
 * 시험이 바꿔 넣은 [PasswordHasher] 는 그대로 쓴다.
 */
fun PasswordHasher.fastHash(password: String): String =
    if (this is BcryptPasswordHasher) "{bcrypt}" + requireNotNull(fastBcrypt.encode(password)) else hash(password)
