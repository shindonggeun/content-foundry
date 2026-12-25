package foundry.application.channel

/** 뒤의 역할이 앞의 역할을 포함한다. 순서를 바꾸면 권한이 바뀐다. */
enum class ChannelRole { VIEWER, EDITOR, REVIEWER, OWNER }

/** 채널 안에서 하는 행동과 필요한 최소 역할. 표는 `docs/contracts.md` 에 있다. */
enum class ChannelAction(val minimumRole: ChannelRole) {
    /** 작업과 상태 조회 */
    VIEW(ChannelRole.VIEWER),

    /** 작업 접수 */
    START_JOB(ChannelRole.EDITOR),
}
