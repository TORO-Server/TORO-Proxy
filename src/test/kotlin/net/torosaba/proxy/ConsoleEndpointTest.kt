package net.torosaba.proxy

import com.google.gson.JsonParser
import net.kyori.adventure.text.Component
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Properties
import java.util.concurrent.CompletableFuture

class ConsoleEndpointTest {
    private val fast = ConsoleRunner(futureWaitMillis = 300, idleMillis = 100, capMillis = 1_000)

    @Test
    fun `合言葉の照合`() {
        assertTrue(ConsoleToken.matches("secret-x", "secret-x"))
        assertFalse(ConsoleToken.matches("secret-x", "secret-y"))
        assertFalse(ConsoleToken.matches("secret-x", "secret-"))
        assertFalse(ConsoleToken.matches("secret-x", null))
        assertFalse(ConsoleToken.matches("", ""))
        assertTrue(ConsoleToken.matches("あ", "あ"))
    }

    @Test
    fun `設定 console-token の既定は空`() {
        val base = Properties().apply { setProperty("main-servers", "toro") }
        assertEquals("", ProxyConfig.from(base).consoleToken)
        base.setProperty("console-token", "  abc  ")
        assertEquals("abc", ProxyConfig.from(base).consoleToken)
    }

    @Test
    fun `JSON の要求と応答`() {
        assertEquals("glist", ConsoleJson.parseCommand("""{"command":"glist"}"""))
        assertNull(ConsoleJson.parseCommand("""{"cmd":"glist"}"""))
        assertNull(ConsoleJson.parseCommand("""{"command":1}"""))
        assertNull(ConsoleJson.parseCommand("not json"))
        assertNull(ConsoleJson.parseCommand("[]"))
        assertEquals("""{"ok":true,"response":"a\nb"}""", ConsoleJson.response(true, "a\nb"))
        assertEquals("""{"ok":false,"response":"","error":"unknown command"}""", ConsoleJson.response(false, "", "unknown command"))
    }

    @Test
    fun `実行元は全権限で、Component を平文 1 行として集める`() {
        val source = CapturingConsoleSource()
        assertEquals(com.velocitypowered.api.permission.Tristate.TRUE, source.getPermissionValue("velocity.command.reload"))
        source.sendMessage(Component.text("a").append(Component.text("b")))
        source.sendMessage(Component.text("c"))
        assertEquals(2, source.lineCount())
        assertEquals("ab\nc", source.text())
    }

    @Test
    fun `未知のコマンドは出力が無ければ unknown command`() {
        val r = fast.run("nope") { _, _ -> CompletableFuture.completedFuture(false) }
        assertFalse(r.ok)
        assertEquals("unknown command", r.error)
        assertEquals("", r.response)
    }

    @Test
    fun `完了後に届く行も集める`() {
        val r = fast.run("send") { source, _ ->
            source.sendMessage(Component.text("first"))
            Thread { Thread.sleep(40); source.sendMessage(Component.text("late")) }.start()
            CompletableFuture.completedFuture(true)
        }
        assertTrue(r.ok)
        assertNull(r.error)
        assertEquals("first\nlate", r.response)
    }

    @Test
    fun `完了しない実行は集めた分と error を返す`() {
        val r = fast.run("hang") { source, _ ->
            source.sendMessage(Component.text("partial"))
            CompletableFuture<Boolean>()
        }
        assertFalse(r.ok)
        assertEquals("partial", r.response)
        assertTrue(r.error!!.startsWith("command did not complete"))
    }

    @Test
    fun `HTTP の認証と無効時の 404 と status の独立`() {
        val port = ServerSocket(0).use { it.localPort }
        val logger = LoggerFactory.getLogger("test")
        val slow = CompletableFuture<Boolean>()
        val server = StatusServer(logger, "127.0.0.1", port, { 7 }, "tok") { source, cmd ->
            if (cmd == "slow") slow else {
                source.sendMessage(Component.text("ran $cmd"))
                CompletableFuture.completedFuture(true)
            }
        }
        val disabledPort = ServerSocket(0).use { it.localPort }
        val disabled = StatusServer(logger, "127.0.0.1", disabledPort, { 0 })
        server.start()
        try {
            val http = HttpClient.newHttpClient()
            fun post(token: String?, body: String): HttpResponse<String> {
                val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/console")).POST(HttpRequest.BodyPublishers.ofString(body))
                if (token != null) b.header("X-Console-Token", token)
                return http.send(b.build(), HttpResponse.BodyHandlers.ofString())
            }
            assertEquals(401, post(null, """{"command":"x"}""").statusCode())
            assertEquals(401, post("bad", """{"command":"x"}""").statusCode())
            assertEquals(400, post("tok", "oops").statusCode())
            val ok = post("tok", """{"command":"list"}""")
            assertEquals(200, ok.statusCode())
            val json = JsonParser.parseString(ok.body()).asJsonObject
            assertTrue(json.get("ok").asBoolean)
            assertEquals("ran list", json.get("response").asString)

            // 遅いコンソール呼び出しの最中でも /status は即座に返る
            val pending = http.sendAsync(
                HttpRequest.newBuilder(URI("http://127.0.0.1:$port/console")).header("X-Console-Token", "tok")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"command":"slow"}""")).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            val started = System.nanoTime()
            val status = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/status")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, status.statusCode())
            assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
            slow.complete(true)
            assertEquals(200, pending.get().statusCode())
        } finally {
            server.stop()
        }
        // console-token が空なら /console は存在しない扱い
        disabled.start()
        try {
            val r = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI("http://127.0.0.1:$disabledPort/console"))
                    .header("X-Console-Token", "")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"command":"x"}""")).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(404, r.statusCode())
        } finally {
            disabled.stop()
        }
    }
}
