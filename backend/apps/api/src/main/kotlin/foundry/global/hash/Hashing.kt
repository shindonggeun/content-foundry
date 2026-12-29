package foundry.global.hash

import java.security.MessageDigest
import java.util.HexFormat

/** 값마다 길이를 붙여 ("ab","c") 와 ("a","bc") 를 구분한 SHA-256. */
fun stableHash(vararg parts: String): String =
    sha256Hex(parts.joinToString("") { "${it.length}:$it" }.toByteArray())

internal fun sha256Hex(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
