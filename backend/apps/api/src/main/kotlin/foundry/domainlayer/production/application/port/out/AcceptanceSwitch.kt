package foundry.domainlayer.production.application.port.out

/** 이 환경이 1차 확인을 접수하는지. 합성할 worker 를 올리기 전에 받으면 작업이 쌓인다. */
fun interface AcceptanceSwitch {
    fun isOn(): Boolean
}
