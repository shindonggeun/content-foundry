package foundry

import foundry.application.notification.PushEndpoints
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** P3-11: 정해 둔 푸시 서비스로만 보낸다. */
class PushEndpointsTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "https://fcm.googleapis.com/fcm/send/abc:def_-",
            "https://fcm.googleapis.com/wp/abc",
            "https://updates.push.services.mozilla.com/wpush/v2/gAAAA",
            "https://web.push.apple.com/QGk3",
            "https://wns2-pn1p.notify.windows.com/w/?token=BQYAAAC%2b",
            // 경로와 query 는 허용한 서비스가 해석한다
            "https://fcm.googleapis.com/x?u=http://10.0.0.1/",
        ],
    )
    fun `push services are allowed`(endpoint: String) = assertTrue(PushEndpoints.allows(endpoint))

    @ParameterizedTest
    @ValueSource(
        strings = [
            // 형식
            "http://fcm.googleapis.com/x", "HTTPS://fcm.googleapis.com/x", "https://fcm.googleapis.com/x y",
            "https://fcm.googleapis.com", "https://fcm.googleapis.com/", "https:///fcm.googleapis.com/x", "",
            // 포트와 대문자는 저장 형태를 하나로 두려고 거절한다
            "https://FCM.googleapis.com/x", "https://fcm.googleapis.com:443/x", "https://fcm.googleapis.com:8443/x",
            // 사용자 정보와 fragment 로 host 를 숨김
            "https://fcm.googleapis.com@evil.example/x", "https://user:pw@fcm.googleapis.com/x",
            "https://evil.example%23@fcm.googleapis.com/x", "https://fcm.googleapis.com\\@evil.example/x",
            "https://evil.example/x#.push.apple.com", "https://fcm.googleapis.com/x#a",
            // 비슷한 host
            "https://evil.example/.push.apple.com", "https://fcm.googleapis.com.evil.example/x",
            "https://evilfcm.googleapis.com/x", "https://fcm.googleapis.com%2eevil.example/x",
            "https://xn--fcm-googleapis-com.evil.example/x", "https://web.push.apple.com./x",
            "https://.push.apple.com/x", "https://push.apple.com/x", "https://a_b.push.apple.com/x",
            // 내부망
            "https://127.0.0.1/x", "https://[::1]/x", "https://169.254.169.254/latest", "https://localhost/x",
        ],
    )
    fun `everything else is refused`(endpoint: String) = assertFalse(PushEndpoints.allows(endpoint))

    @Test
    fun `length is limited`() {
        val base = "https://fcm.googleapis.com/"
        assertTrue(PushEndpoints.allows(base + "a".repeat(2048 - base.length)))
        assertFalse(PushEndpoints.allows(base + "a".repeat(2049 - base.length)))
    }
}
