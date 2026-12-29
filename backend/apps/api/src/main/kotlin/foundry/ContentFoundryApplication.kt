package foundry

import foundry.domainlayer.connection.adapter.`in`.cli.chatGptMain
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class ContentFoundryApplication

fun main(args: Array<String>) {
    if (args.firstOrNull() == "chatgpt") chatGptMain(args.drop(1))
    runApplication<ContentFoundryApplication>(*args)
}
