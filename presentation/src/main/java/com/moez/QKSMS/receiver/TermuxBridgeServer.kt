/*
 * Termux bridge server for QUIK.
 *
 * Uses a loopback TCP socket (127.0.0.1) instead of an abstract LocalSocket:
 * Android SELinux forbids two unrelated normal apps from connecting to each
 * other's abstract unix sockets ("Permission denied"), so the Termux:API-style
 * LocalServerSocket cannot work for third-party apps. A TCP socket bound to
 * loopback has no such restriction and stays entirely on-device.
 *
 * Protocol: one command line terminated by '\n'; the JSON result is written
 * back on the same connection and the connection is closed to signal "done".
 * Every command must be prefixed with a shared token: "<token> <command> ..."
 */
package dev.octoshrimpy.quik.receiver

import android.content.Context
import dev.octoshrimpy.quik.interactor.DeleteMessages
import dev.octoshrimpy.quik.model.Message
import dev.octoshrimpy.quik.util.Preferences
import io.realm.Realm
import io.realm.Sort
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.net.InetAddress
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject

class TermuxBridgeServer @Inject constructor() {

    @Inject lateinit var prefs: Preferences
    @Inject lateinit var deleteMessages: DeleteMessages

    /** Called once from QKApplication.onCreate */
    fun start(context: Context) {
        val appContext = context.applicationContext
        Thread {
            try {
                // Bind only to loopback: reachable on-device, never from the network.
                val server = ServerSocket(PORT, 64, InetAddress.getByName("127.0.0.1"))
                Timber.i("TermuxBridge listening on 127.0.0.1:$PORT")
                while (!server.isClosed) {
                    handle(appContext, server.accept())
                }
            } catch (e: Throwable) {
                Timber.w(e, "TermuxBridge server stopped")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun handle(context: Context, conn: java.net.Socket) {
        try {
            conn.use { c ->
                val input = c.getInputStream()
                val out = c.outputStream

                val sb = StringBuilder()
                while (true) {
                    val b = input.read()
                    if (b == -1 || b == NEWLINE) break
                    sb.append(b.toChar())
                }
                val line = sb.toString().trim()
                val argv = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val result = if (argv.isEmpty() || argv[0] != TOKEN) {
                    errorJson("bad token")
                } else {
                    doCommand(argv.drop(1))
                }
                out.write(result.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (e: Throwable) {
            Timber.w(e, "quik bridge handle failed")
        }
    }

    private fun doCommand(argv: List<String>): String {
        if (argv.isEmpty()) return errorJson("empty command")
        return when (argv[0]) {
            "ping" -> JSONObject().put("ok", true).put("pong", true).toString()
            "mute" -> {
                prefs.muteAll.set(true)
                JSONObject().put("ok", true).put("muted", true).toString()
            }
            "unmute" -> {
                prefs.muteAll.set(false)
                JSONObject().put("ok", true).put("muted", false).toString()
            }
            "mute_status" -> JSONObject().put("ok", true).put("muted", prefs.muteAll.get()).toString()
            "list" -> listMessages(argv.getOrNull(1)?.toIntOrNull() ?: DEFAULT_LIMIT)
            "delete" -> doDelete(argv)
            else -> errorJson("unknown command: ${argv[0]}")
        }
    }

    /** List messages from QUIK's own Realm, returning QUIK primary-key ids. */
    private fun listMessages(rawLimit: Int): String {
        return try {
            val limit = rawLimit.coerceIn(1, MAX_LIMIT)
            val realm = Realm.getDefaultInstance()
            val results = realm.where(Message::class.java)
                .`in`("type", arrayOf(Message.TYPE_SMS, Message.TYPE_MMS))
                .sort("date", Sort.DESCENDING)
                .findAll()
            val arr = JSONArray()
            val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            val count = minOf(limit, results.size)
            for (i in 0 until count) {
                val m = results[i] ?: continue
                val obj = JSONObject()
                obj.put("id", m.id)
                obj.put("threadId", m.threadId)
                obj.put("number", m.address)
                obj.put("body", m.body.take(MAX_BODY))
                obj.put("date", formatter.format(Date(m.date)))
                arr.put(obj)
            }
            realm.close()
            arr.toString()
        } catch (e: Throwable) {
            Timber.w(e, "quik list failed")
            errorJson("list failed: ${e.message}")
        }
    }

    /** Delete specific messages by QUIK id. Usage: delete <threadId> <id1,id2,...> */
    private fun doDelete(argv: List<String>): String {
        val threadId = argv.getOrNull(1)?.toLongOrNull()
        val ids = argv.getOrNull(2)
            ?.split(",")
            ?.mapNotNull { it.trim().toLongOrNull() }
            ?: emptyList()
        if (threadId == null || ids.isEmpty()) {
            return errorJson("usage: delete <threadId> <id1,id2,...>")
        }
        // execute() is async; block until it finishes so the socket can reply
        val latch = CountDownLatch(1)
        var result = errorJson("delete timeout")
        deleteMessages.execute(DeleteMessages.Params(ids, threadId)) {
            result = JSONObject().put("ok", true).put("deleted", ids.size).toString()
            latch.countDown()
        }
        try {
            latch.await(10, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return result
    }

    private fun errorJson(message: String) =
        JSONObject().put("ok", false).put("error", message).toString()

    companion object {
        private const val PORT = 18765
        private const val TOKEN = "quik-tmx-2026x7k"
        private const val NEWLINE = 10
        private const val DEFAULT_LIMIT = 10
        private const val MAX_LIMIT = 100
        private const val MAX_BODY = 200
    }
}
