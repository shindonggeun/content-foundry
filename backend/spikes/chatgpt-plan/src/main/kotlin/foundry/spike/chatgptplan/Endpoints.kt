package foundry.spike.chatgptplan

import java.net.URI

/** 호출할 주소. 실행할 때는 [OPENAI] 만 쓰고, 환경변수나 인자로 바꿀 수 없다. 테스트만 가짜 서버를 넣는다. */
class Endpoints(
    val issuer: String,
    val authorize: URI,
    val token: URI,
    val discovery: URI,
    /** 끝에 `/` 가 없는 API 주소. access token 은 여기에만 보낸다. */
    val api: String,
    /** discovery 응답에서 읽은 주소를 믿어도 되는지. */
    val trusts: (URI) -> Boolean,
) {
    companion object {
        val OPENAI = Endpoints(
            issuer = "https://auth.openai.com",
            authorize = URI("https://auth.openai.com/api/accounts/authorize"),
            token = URI("https://auth.openai.com/api/accounts/oauth/token"),
            discovery = URI("https://auth.openai.com/.well-known/openid-configuration"),
            api = "https://api.openai.com/v1",
            trusts = { it.scheme == "https" && it.host == "auth.openai.com" && it.port in setOf(-1, 443) && it.userInfo == null },
        )
    }
}
