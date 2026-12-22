package app.skein.field.net

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** A loopback HTTP server that keeps every request it receives, on any path. */
internal class RecordingServer(
    private val respond: (HttpExchange) -> Unit,
) : AutoCloseable {
    data class Recorded(
        val method: String,
        val uri: String,
        val headers: Map<String, List<String>>,
        val body: String,
    )

    val requests = CopyOnWriteArrayList<Recorded>()
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = executor
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val headers = exchange.requestHeaders.mapKeys { (name, _) -> name.lowercase() }
            requests += Recorded(exchange.requestMethod, exchange.requestURI.toString(), headers, body)
            exchange.use(respond)
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }

    companion object {
        fun replying(
            status: Int,
            body: String,
            vararg headers: Pair<String, String>,
        ) = RecordingServer { exchange ->
            headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
        }
    }
}
