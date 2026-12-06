/*
 * Termux bridge server for QUIK.
 *
 * Mirrors Termux:API's primary channel: a resident LocalServerSocket that the
 * Termux side connects to directly with socat. No broadcasts, no Termux:API,
 * no root, no signature match. The command set matches the old broadcast
 * receiver (ping / mute / unmute / mute_status / list / delete).
 *
 * Protocol: one command line terminated by '\n'; the JSON result is written
 * back on the same connection and the connection is closed to signal "done".
 */
package dev.octoshrimpy.quik.receiver

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import dev.octoshrimpy.quik.interactor.DeleteMessages
import dev.octoshrimpy.quik.model.Message
import dev.octoshrimpy.quik.util.Preferences
import io.realm.Realm
import io.realm.Sort
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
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
            val termuxUid = try {
                appContext.packageManager.getApplicationInfo(TERMUX_PACKAGE, 0).uid
            } catch (e: Throwable) {
                Timber.w(e, "Termux not installed, TermuxBridge disabled")
                return@Thread
            }
            try {
                val server = LocalServerSocket(LISTEN_ADDRESS)
                Timber.i("TermuxBridge listening on $LISTEN_ADDRESS")
                while (true) {
                    handle(appContext, termuxUid, server.accept())
                }
            } catch (e: Throwable) {
                Timber.w(e, "TermuxBridge server stopped")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun handle(context: Context, termuxUid: Int, conn: LocalSocket) {
        try {
            conn.use { c ->
                // Security: only accept connections from Termux's uid
                if (c.peerCredentials.uid != termuxUid) return
                val input = c.inputStream
                val out = c.outputStream

                val sb = StringBuilder()
                while (true) {
                    val b = input.read()
                    if (b == -1 || b == NEWLINE) break
                    sb.append(b.toChar())
                }
                val cmd = sb.toString().trim()
                val result = doCommand(cmd)
                out.write(result.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (e: Throwable) {
            Timber.w(e, "quik bridge handle failed")
        }
    }

    private fun doCommand(cmd: String): String {
        if (cmd.isEmpty()) return errorJson("empty command")
        val argv = cmd.split(Regex("\\s+")).filter { it.isNotEmpty() }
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
        private const val LISTEN_ADDRESS = "dev.octoshrimpy.quik://listen"
        private const val TERMUX_PACKAGE = "com.termux"
        private const val NEWLINE = 10
        private const val DEFAULT_LIMIT = 10
        private const val MAX_LIMIT = 100
        private const val MAX_BODY = 200
    }
}
