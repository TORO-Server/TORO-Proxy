package net.torosaba.proxy

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.velocitypowered.api.permission.Tristate
import com.velocitypowered.api.proxy.ConsoleCommandSource
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.kyori.adventure.translation.GlobalTranslator
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** POST /console の合言葉の照合。長さや一致位置が時間に出ないよう、定数時間で比べる */
object ConsoleToken {
    fun matches(expected: String, provided: String?): Boolean {
        if (expected.isEmpty() || provided == null) return false
        return MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), provided.toByteArray(Charsets.UTF_8))
    }
}

/** POST /console の要求と応答の JSON (Velocity が持つ Gson を使う。追加依存なし) */
object ConsoleJson {
    /** {"command": "..."} から command を取り出す。形が違うときは null */
    fun parseCommand(body: String): String? = try {
        val element = JsonParser.parseString(body)
        val command = if (element.isJsonObject) element.asJsonObject.get("command") else null
        if (command != null && command.isJsonPrimitive && command.asJsonPrimitive.isString) command.asString else null
    } catch (e: RuntimeException) {
        null
    }

    fun response(ok: Boolean, response: String, error: String? = null): String {
        val obj = JsonObject()
        obj.addProperty("ok", ok)
        obj.addProperty("response", response)
        if (error != null) obj.addProperty("error", error)
        return obj.toString()
    }

    fun error(message: String): String {
        val obj = JsonObject()
        obj.addProperty("ok", false)
        obj.addProperty("error", message)
        return obj.toString()
    }
}

/**
 * コンソールと同じ権限で動く、応答を集めるだけのコマンド実行元。
 * コマンドの許可・不許可の方針は持たない (認可は呼び出し側の層にある)。
 * 受け取った Component は、翻訳 (Locale.US) してから平文にして 1 行として集める。
 */
class CapturingConsoleSource : ConsoleCommandSource {
    private val collected = ArrayList<String>()
    @Volatile var lastLineAtNanos: Long = System.nanoTime()
        private set

    override fun getPermissionValue(permission: String): Tristate = Tristate.TRUE

    override fun sendMessage(message: Component) {
        val text = PlainTextComponentSerializer.plainText().serialize(GlobalTranslator.render(message, Locale.US))
        synchronized(collected) { collected.add(text) }
        lastLineAtNanos = System.nanoTime()
    }

    fun lineCount(): Int = synchronized(collected) { collected.size }

    fun text(): String = synchronized(collected) { collected.joinToString("\n") }
}

class ConsoleResult(val ok: Boolean, val response: String, val error: String?)

/** コマンドを 1 回実行して応答を集める。完了の規則は契約どおり (下記の定数) */
class ConsoleRunner(
    private val futureWaitMillis: Long = 5_000,
    private val idleMillis: Long = 1_000,
    private val capMillis: Long = 8_000,
) {
    fun run(command: String, execute: (CapturingConsoleSource, String) -> CompletableFuture<Boolean>): ConsoleResult {
        val start = System.nanoTime()
        val source = CapturingConsoleSource()
        val future = try {
            execute(source, command)
        } catch (e: RuntimeException) {
            return ConsoleResult(false, source.text(), "execution failed: ${e.javaClass.simpleName}")
        }
        var handled: Boolean? = null
        var error: String? = null
        try {
            handled = future.get(futureWaitMillis, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            error = "command did not complete within ${futureWaitMillis / 1000.0} s"
        } catch (e: ExecutionException) {
            error = "execution failed: ${(e.cause ?: e).javaClass.simpleName}"
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            error = "interrupted"
        }
        // 完了後に別スレッドから届く応答を、無音が idleMillis 続くか、全体が capMillis に達するまで集める
        var quietSince = maxOf(System.nanoTime(), source.lastLineAtNanos)
        val capAt = start + TimeUnit.MILLISECONDS.toNanos(capMillis)
        while (true) {
            val now = System.nanoTime()
            quietSince = maxOf(quietSince, source.lastLineAtNanos)
            if (now - quietSince >= TimeUnit.MILLISECONDS.toNanos(idleMillis) || now >= capAt) break
            try {
                Thread.sleep(20)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val text = source.text()
        if (error == null && handled == false && source.lineCount() == 0) {
            return ConsoleResult(false, text, "unknown command")
        }
        return ConsoleResult(error == null, text, error)
    }
}
