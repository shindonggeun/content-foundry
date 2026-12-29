package foundry.domainlayer.provider.domain.model

import foundry.global.hash.sha256Hex

class ProviderResult(val artifacts: List<Artifact>, val receipt: UsageReceipt)

/** 파일 전체를 메모리에 둔다. P3 에서 영상을 다루기 전에 파일이나 스트림으로 바꾼다. */
class Artifact(val mediaType: String, val bytes: ByteArray) {
    val sha256: String = sha256Hex(bytes)
}
