package foundry.domainlayer.notification.domain.model

import java.net.URI
import java.net.URISyntaxException

/**
 * 푸시를 보내도 되는 주소. 주소는 사용자가 등록하므로, 정해 둔 푸시 서비스가 아니면 서버가 내부망으로 요청을 보내게 된다.
 * 등록할 때와 보낼 때 같은 판정을 쓴다. 목록은 설정으로 바꿀 수 없다.
 */
object PushEndpoints {
    const val MAX_LENGTH = 2048
    val FORMAT = Regex("https://[!-~]+")

    private val HOSTS = setOf("fcm.googleapis.com", "updates.push.services.mozilla.com")
    private val HOST_SUFFIXES = listOf(".push.apple.com", ".notify.windows.com")

    fun allows(endpoint: String): Boolean = try {
        allows(URI(endpoint))
    } catch (_: URISyntaxException) {
        false
    }

    /** 요청에 쓸 바로 그 [endpoint] 를 검사한다. 글자를 따로 검사하면 해석이 어긋난 주소가 통과한다. */
    fun allows(endpoint: URI): Boolean {
        val text = endpoint.toString()
        val host = endpoint.host ?: return false
        return text.length <= MAX_LENGTH && FORMAT.matches(text) &&
            // 포트, 사용자 정보, 대문자가 있으면 다르다
            endpoint.rawAuthority == host &&
            endpoint.rawFragment == null &&
            endpoint.rawPath.length >= 2 &&
            (host in HOSTS || HOST_SUFFIXES.any { host.endsWith(it) && host.length > it.length })
    }
}
