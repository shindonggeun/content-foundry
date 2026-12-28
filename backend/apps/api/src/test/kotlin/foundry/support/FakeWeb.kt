package foundry.support

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ServerSocketFactory
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.inputStream

/** 127.0.0.1 에만 여는 가짜 웹 서버. [answer] 가 쓴 바이트를 그대로 보내므로 HTTP 에 어긋난 응답도 만든다. */
class FakeWeb(tls: SSLContext? = null) : AutoCloseable {
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val server = (tls?.serverSocketFactory ?: ServerSocketFactory.getDefault())
        .createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val closed = Semaphore(0)
    val port = server.localPort

    /** 받은 요청의 첫 줄부터 빈 줄 앞까지. */
    val requests = CopyOnWriteArrayList<String>()

    /** TLS 클라이언트가 알려 준 이름. */
    val serverNames = CopyOnWriteArrayList<String>()

    @Volatile
    var answer: (request: String, out: OutputStream) -> Unit = { _, out -> out.reply("본문") }

    /** 연결 하나를 다룬다. HTTP 요청을 받기 전에 멈추는 서버를 만들 때만 바꾼다. */
    @Volatile
    var serve: (Socket) -> Unit = ::serveHttp

    init {
        executor.execute {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                executor.execute {
                    try {
                        socket.use(serve)
                    } catch (_: IOException) {
                        // 클라이언트가 끊었다
                    }
                    closed.release()
                }
            }
        }
    }

    /** 연결 하나가 끝날 때까지 기다린다. */
    fun awaitClosed(): Boolean = closed.tryAcquire(5, SECONDS)

    private fun serveHttp(socket: Socket) {
        if (socket is SSLSocket) {
            socket.startHandshake()
            (socket.session as ExtendedSSLSession).requestedServerNames.forEach { serverNames += (it as SNIHostName).asciiName }
        }
        val lines = generateSequence { socket.inputStream.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val request = lines.joinToString("\r\n")
        requests += request
        answer(request, socket.outputStream)
    }

    private fun InputStream.readLine(): String? {
        val line = StringBuilder()
        while (true) {
            val byte = read()
            if (byte < 0) return null
            if (byte == '\n'.code) return line.toString().removeSuffix("\r")
            line.append(byte.toChar())
        }
    }

    override fun close() {
        server.close()
        executor.shutdownNow()
    }
}

/** 형식을 지킨 응답 하나. */
fun OutputStream.reply(body: String, type: String = "text/plain", status: Int = 200, vararg headers: String) {
    val bytes = body.toByteArray()
    val head = listOf("HTTP/1.1 $status X", "Content-Type: $type", "Content-Length: ${bytes.size}") + headers
    write(head.joinToString("\r\n", postfix = "\r\n\r\n").toByteArray() + bytes)
}

/** 클라이언트가 끊을 때까지 한 바이트씩 보낸다. */
fun OutputStream.drip(byte: Char) {
    while (true) {
        write(byte.code)
        flush()
        Thread.sleep(20)
    }
}

/** [name] 의 자체 서명 인증서. [client] 는 이 인증서만 믿는다. */
class TestTls(name: String) {
    val server: SSLContext
    val client: SSLContext

    init {
        val store = keyStore(name)
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, PASSWORD) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        server = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        client = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    }

    /** JDK 에 인증서를 만드는 공개 API 가 없어 keytool 을 쓴다. */
    @OptIn(ExperimentalPathApi::class)
    private fun keyStore(name: String): KeyStore {
        val folder = Files.createTempDirectory("test-tls")
        try {
            val file = folder.resolve("server.p12")
            val keytool = ProcessBuilder(
                "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", "server", "-keyalg", "EC",
                "-dname", "CN=test", "-ext", "san=dns:$name", "-storetype", "PKCS12", "-storepass", String(PASSWORD),
                "-keystore", "$file",
            ).redirectErrorStream(true).start()
            val output = keytool.inputStream.bufferedReader().readText()
            check(keytool.waitFor() == 0) { output }
            return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD) } }
        } finally {
            folder.deleteRecursively()
        }
    }

    private companion object {
        val PASSWORD = "test-only".toCharArray()
    }
}
