package foundry

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class ContentFoundryApplication

fun main(args: Array<String>) {
    runApplication<ContentFoundryApplication>(*args)
}
