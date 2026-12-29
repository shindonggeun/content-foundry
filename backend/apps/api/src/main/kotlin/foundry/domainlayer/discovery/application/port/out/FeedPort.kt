package foundry.domainlayer.discovery.application.port.out

import java.time.Instant

/** 피드의 항목 하나. 요약과 본문은 읽지 않는다. [id] 는 피드 안에서 항목을 구별하는 값이고 제목이 바뀌어도 같다. */
class FeedItem(val id: String, val title: String, val link: String?, val publishedAt: Instant?)

sealed interface FeedOutcome {
    /** 최근에 발행한 것부터. */
    class Read(val items: List<FeedItem>) : FeedOutcome

    /** [code] 는 화면과 로그에 남는다. 주소나 응답의 글을 넣지 않는다. */
    class Failed(val code: String) : FeedOutcome
}

/**
 * 등록한 출처의 주소만 받는다. 구현은 접속할 때마다 내부 네트워크로 풀리는 주소와 다른 호스트로 옮겨 가는 응답을 막아야 한다.
 * interrupt 를 받으면 표시를 남긴 채 바로 끝낸다. 그때의 결과는 쓰지 않는다.
 */
fun interface FeedPort {
    fun read(url: String): FeedOutcome
}
