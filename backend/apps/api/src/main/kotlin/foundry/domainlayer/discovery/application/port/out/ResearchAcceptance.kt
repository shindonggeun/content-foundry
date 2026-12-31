package foundry.domainlayer.discovery.application.port.out

/** 이 환경이 조사 작업을 접수하는지. 조사할 worker 를 올리기 전에 받으면 작업이 쌓이고, 주제마다 하나라 다음 접수도 막힌다. */
fun interface ResearchAcceptance {
    fun isOn(): Boolean
}
