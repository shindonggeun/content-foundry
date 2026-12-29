package foundry.domainlayer.connection.domain.model

enum class UsePurpose {
    /** 연결한 사용자가 직접 시작한 요청 */
    USER_REQUEST,

    /** 사람 없이 도는 예약 작업. 따로 동의해야 한다. */
    SCHEDULED_JOB,
}
