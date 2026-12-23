package foundry.support

import java.io.File

/** `contracts/kafka/topics.txt` 의 토픽 이름과 보존 기간(ms). */
fun readTopicManifest(): Map<String, Long> =
    File(System.getProperty("topics.file")).readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .associate { line -> line.split(" ").let { (name, retention) -> name to retention.toLong() } }
