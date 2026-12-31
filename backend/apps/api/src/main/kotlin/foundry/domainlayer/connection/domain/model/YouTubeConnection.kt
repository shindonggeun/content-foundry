package foundry.domainlayer.connection.domain.model

import java.time.Instant
import java.util.UUID

enum class YouTubeConnectionStatus {
    /** 승인을 받았지만 맞는 채널인지 사람이 확인하지 않았다. 업로드에 쓰지 못한다. */
    PENDING,
    CONNECTED,

    /** Google 이 갱신을 거절해 토큰을 지웠다. */
    RECONNECT_REQUIRED,
    DISCONNECTED,
}

/** `channels.list` 가 답한 채널. */
class YouTubeChannel(val id: String, val title: String)

/** 콘텐츠 채널의 YouTube 연결. 토큰은 담지 않고 필요한 곳이 따로 읽는다. */
class YouTubeConnection(
    val connectionId: UUID,
    val status: YouTubeConnectionStatus,
    val channel: YouTubeChannel,
    val lastConfirmedChannelId: String?,
    val authorizedAt: Instant,
    val confirmedAt: Instant?,
    val remoteRevocation: RemoteRevocation?,
) {
    /** 확인을 기다리는 채널이 앞서 확인한 채널과 다를 때 앞의 채널 ID. */
    val replacedChannelId: String?
        get() = lastConfirmedChannelId?.takeIf { status == YouTubeConnectionStatus.PENDING && it != channel.id }
}

/** 암호화한 비밀값과 그 키의 지문. */
class SealedSecret(val keyId: String, val bytes: ByteArray)

/** 다른 콘텐츠 채널이 이 YouTube 채널에 연결되어 있다. */
class YouTubeChannelInUseException : ConnectionException("다른 콘텐츠 채널이 연결한 YouTube 채널입니다.")
