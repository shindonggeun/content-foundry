package foundry.domainlayer.channel.domain.model

/** 뒤의 역할이 앞의 역할을 포함한다. 순서를 바꾸면 권한이 바뀐다. */
enum class ChannelRole { VIEWER, EDITOR, REVIEWER, OWNER }

/** 채널 안에서 하는 행동과 필요한 최소 역할. 표는 `docs/contracts.md` 에 있다. */
enum class ChannelAction(val minimumRole: ChannelRole) {
    /** 작업과 상태, 파일 조회 */
    VIEW(ChannelRole.VIEWER),

    /** 채널 이름과 제작 설정, 말투, 발음 사전 변경, 소재 출처 등록 */
    MANAGE_SETTINGS(ChannelRole.OWNER),

    /** YouTube 채널의 연결, 확인, 해제 */
    MANAGE_CONNECTION(ChannelRole.OWNER),

    /** 작업 접수 */
    START_JOB(ChannelRole.EDITOR),

    /** 실패한 작업의 재시도, 작업 취소 */
    CONTROL_JOB(ChannelRole.EDITOR),

    /** 외부 상태나 토픽을 확인해야 하는 작업의 재발행과 종료 */
    RECONCILE_JOB(ChannelRole.OWNER),

    /** 파일 접수, 올리기, 확정 */
    IMPORT_ASSET(ChannelRole.EDITOR),

    /** 확정한 수동 업로드의 영구 삭제 접수 */
    DELETE_ASSET(ChannelRole.OWNER),

    /** 소재 후보와 주제 등록, 콘텐츠 생성과 편집, 프롬프트 템플릿 편집 */
    EDIT_CONTENT(ChannelRole.EDITOR),

    /** 음악과 효과음의 이용 권리 확인 */
    CONFIRM_RIGHTS(ChannelRole.REVIEWER),

    /** 조사 회차의 원문 검토 */
    REVIEW_EVIDENCE(ChannelRole.REVIEWER),

    /** 조사 회차의 근거 승인과 반려 */
    APPROVE_EVIDENCE(ChannelRole.REVIEWER),

    /** 대본과 장면의 승인과 반려 */
    APPROVE_SCRIPT(ChannelRole.REVIEWER),

    /** 완성본의 승인과 반려 */
    APPROVE_FINAL_VIDEO(ChannelRole.REVIEWER),
}
