package foundry.domainlayer.channel.domain.model

import java.text.Normalizer

/**
 * 길이와 글자 규칙 말고 채널 이름이 틀린 이유. 맞으면 null.
 *
 * 눈에 같은 이름이 다른 글자로 저장되지 않게 한다. 보낸 글자와 응답이 같아야 하므로 조용히 고치지 않는다.
 */
fun channelNameProblem(name: String): String? =
    if (Normalizer.isNormalized(name, Normalizer.Form.NFC)) null else "NFC 로 정규화한 글자여야 합니다"
