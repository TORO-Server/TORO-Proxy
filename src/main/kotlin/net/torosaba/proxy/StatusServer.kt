package net.torosaba.proxy

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.slf4j.Logger
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/** ステータスエンドポイントの応答 JSON を作る。純粋関数なので単体テストで確かめる */
object StatusJson {
    fun build(online: Int, epoch: Long): String = "{\"online\":$online,\"epoch\":$epoch}"
}

/**
 * サーバー側のスクリプトが人数を聞くための HTTP サーバー (JDK 標準のみ、追加依存なし)。
 * 返すのは人数と時刻のみで、プレイヤー名等の情報は含めない。
 * 開始に失敗してもプラグイン自体は継続する (呼び出し側は応答が無いことを「不明」として扱う)。
 */
class StatusServer(
    private val logger: Logger,
    private val bind: String,
    private val port: Int,
    private val playerCount: () -> Int,
    /** 空なら POST /console は無効 (404)。値は ProxyConfig.consoleToken */
    private val consoleToken: String = "",
    private val executeCommand: (CapturingConsoleSource, String) -> CompletableFuture<Boolean> =
        { _, _ -> CompletableFuture.completedFuture(false) },
) {
    private val consoleRunner = ConsoleRunner()
    private var server: HttpServer? = null
    private val executor = Executors.newCachedThreadPool(ThreadFactory { runnable ->
        Thread(runnable, "toro-proxy-status-${counter.incrementAndGet()}").apply { isDaemon = true }
    })

    fun start() {
        try {
            val created = HttpServer.create(InetSocketAddress(bind, port), 0)
            created.createContext("/") { exchange -> handle(exchange) }
            created.executor = executor
            created.start()
            server = created
            logger.info("ステータスエンドポイントを開始しました: {}:{}", bind, port)
        } catch (e: Exception) {
            logger.error("ステータスエンドポイントを開始できませんでした ({}:{}): {}", bind, port, e.message)
        }
    }

    fun stop() {
        server?.stop(0)
        server = null
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            when {
                exchange.requestURI.path == "/console" && consoleToken.isNotEmpty() -> handleConsole(exchange)
                exchange.requestURI.path != "/status" -> exchange.sendResponseHeaders(404, -1)
                exchange.requestMethod != "GET" -> exchange.sendResponseHeaders(405, -1)
                else -> {
                    val body = StatusJson.build(playerCount(), Instant.now().epochSecond).toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
            }
        } finally {
            exchange.close()
        }
    }

    /** 認証付きの内部コンソール口。実行に最大 8 秒ほどかかるが、executor は並列 (cached thread pool) なので /status は止まらない */
    private fun handleConsole(exchange: HttpExchange) {
        if (exchange.requestMethod != "POST") {
            exchange.sendResponseHeaders(405, -1)
            return
        }
        if (!ConsoleToken.matches(consoleToken, exchange.requestHeaders.getFirst("X-Console-Token"))) {
            respondJson(exchange, 401, ConsoleJson.error("unauthorized"))
            return
        }
        val raw = exchange.requestBody.use { it.readNBytes(MAX_REQUEST_BYTES + 1) }
        if (raw.size > MAX_REQUEST_BYTES) {
            respondJson(exchange, 413, ConsoleJson.error("request too large"))
            return
        }
        val command = ConsoleJson.parseCommand(String(raw, Charsets.UTF_8))?.trim()
        if (command.isNullOrEmpty()) {
            respondJson(exchange, 400, ConsoleJson.error("invalid request: {\"command\": \"...\"} is required"))
            return
        }
        val result = consoleRunner.run(command, executeCommand)
        respondJson(exchange, 200, ConsoleJson.response(result.ok, result.response, result.error))
    }

    private fun respondJson(exchange: HttpExchange, status: Int, json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private companion object {
        const val MAX_REQUEST_BYTES = 65536
        val counter = AtomicInteger(0)
    }
}
