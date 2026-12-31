package foundry.domainlayer.connection.adapter.out.youtube

import java.net.URI

/** 호출할 주소. 실행할 때는 [GOOGLE] 만 쓰고 설정으로 바꿀 수 없다. 테스트만 가짜 서버를 넣는다. */
class GoogleEndpoints(val authorize: URI, val token: URI, val revoke: URI, val myChannels: URI) {
    companion object {
        val GOOGLE = GoogleEndpoints(
            authorize = URI("https://accounts.google.com/o/oauth2/v2/auth"),
            token = URI("https://oauth2.googleapis.com/token"),
            revoke = URI("https://oauth2.googleapis.com/revoke"),
            myChannels = URI("https://www.googleapis.com/youtube/v3/channels?part=snippet&mine=true"),
        )
    }
}
