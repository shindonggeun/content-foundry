package foundry

import foundry.domainlayer.connection.adapter.`in`.cli.chatGptMain
import foundry.domainlayer.speech.adapter.`in`.cli.listeningTestMain
import foundry.domainlayer.speech.adapter.out.fake.FakeSpeech
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class ContentFoundryApplication

fun main(args: Array<String>) {
    if (args.firstOrNull() == "chatgpt") chatGptMain(args.drop(1))
    if (args.firstOrNull() == "speech-listening-test") listeningTestMain(args.drop(1), FakeSpeech()::generateWav)
    runApplication<ContentFoundryApplication>(*args)
}
