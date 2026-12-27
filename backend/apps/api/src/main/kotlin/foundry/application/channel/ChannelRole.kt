package foundry.application.channel

/** 뒤의 역할이 앞의 역할을 포함한다. 순서를 바꾸면 권한이 바뀐다. */
enum class ChannelRole { VIEWER, EDITOR, REVIEWER, OWNER }

/** 채널 안에서 하는 행동과 필요한 최소 역할. 표는 `docs/contracts.md` 에 있다. */
enum class ChannelAction(val minimumRole: ChannelRole) {
    /** 작업과 상태, 파일 조회 */
    VIEW(ChannelRole.VIEWER),

    /** 제작 설정 변경 */
    MANAGE_SETTINGS(ChannelRole.OWNER),

    /** 작업 접수 */
    START_JOB(ChannelRole.EDITOR),

    /** 파일 접수, 올리기, 확정 */
    IMPORT_ASSET(ChannelRole.EDITOR),

    /** 주제 등록, 콘텐츠 생성 */
    EDIT_CONTENT(ChannelRole.EDITOR),

    /** 음악과 효과음의 이용 권리 확인 */
    CONFIRM_RIGHTS(ChannelRole.REVIEWER),
}
