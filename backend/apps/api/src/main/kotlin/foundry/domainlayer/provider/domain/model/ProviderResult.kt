package foundry.domainlayer.provider.domain.model

import foundry.global.hash.sha256Hex

class ProviderResult(val artifacts: List<Artifact>, val receipt: UsageReceipt)

/**
 * 파일 전체를 메모리에 둔다. 긴 영상을 다루기 전에 파일이나 스트림으로 바꾼다.
 *
 * [durationMs] 는 영상만 적는다. 요청한 길이가 아니라 파일의 길이다. 렌더가 파일을 재서 적힌 길이와 다르면 거절한다.
 */
class Artifact(val mediaType: String, val bytes: ByteArray, val durationMs: Int? = null) {
    val sha256: String = sha256Hex(bytes)
}
