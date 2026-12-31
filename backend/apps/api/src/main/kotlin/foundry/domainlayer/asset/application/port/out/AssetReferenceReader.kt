package foundry.domainlayer.asset.application.port.out

import java.util.UUID

/** 각 ID는 장면, 트랙, 권리 판정, 소리 계획, 줄 음성, 대본 승인, 콘텐츠 또는 근거의 파일 연결 ID다. */
enum class AssetReferenceKind {
    SCENE_VIDEO, MUSIC, EFFECT, RIGHTS_EVIDENCE, SOUND_PLAN,

    /** 이 영상의 마지막 권리 기록이다. 앞 기록은 따로 세지 않는다. 거둔 뒤에도 센다. */
    ASSET_RIGHTS,

    /** 이 파일을 증빙으로 쓴 영상 권리 기록이다. 앞 기록도 센다. */
    ASSET_RIGHTS_EVIDENCE,

    /** 줄 음성의 ID다. 다시 쓰는 트랙은 여럿일 수 있고 지금 쓰는 트랙이 없어도 센다. */
    NARRATION_LINE,

    /** 봉인된 조사 회차의 근거와 파일을 잇는 행의 ID다. */
    CLAIM_EVIDENCE,

    /** 앱이 만든 장면의 그림이나 영상을 잇는 행의 ID다. 앞 제작의 것도 센다. */
    SCENE_ASSET,

    /** 완성본 파일이거나 실행/과거 제작에서 입력으로 사용됐는지 확인할 수 없는 파일이다. */
    RENDER_OUTPUT, ACTIVE_RENDER, RENDER_INPUT_UNVERIFIED, APPROVED_MEDIA_UNVERIFIED,

    /** 연결된 revision의 정황이다. 특정 파일이 승인된 렌더에 포함됐다는 증명은 아니다. */
    SCRIPT_APPROVAL_CONTEXT, APPROVED_CONTENT_CONTEXT, PUBLISHED_CONTENT_CONTEXT,
}

data class AssetReference(val kind: AssetReferenceKind, val id: UUID)

interface AssetReferenceReader {
    /** 호출자 트랜잭션이 끝날 때까지 같은 채널의 READY 행에 대한 신규 FK 참조를 차단한다. */
    fun lockReady(channelId: UUID, assetId: UUID): Boolean

    /** 같은 채널의 READY 파일이 아니면 null. 빈 목록이면 붙잡고 있는 곳이 없다. */
    fun findReadyReferences(channelId: UUID, assetId: UUID): List<AssetReference>?
}
