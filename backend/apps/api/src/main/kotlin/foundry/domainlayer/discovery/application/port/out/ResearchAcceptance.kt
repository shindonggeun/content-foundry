package foundry.domainlayer.discovery.application.port.out

/**
 * 이 환경이 조사 작업을 만드는지. 사람의 접수와, 고른 소재의 조사를 시작하는 예약한 수집이 함께 본다. 조사할 worker 를 올리기
 * 전에 켜면 작업이 쌓이고, 주제마다 하나라 다음 접수도 막힌다.
 */
fun interface ResearchAcceptance {
    fun isOn(): Boolean
}
