/*
 * Termux bridge server for QUIK.
 *
 * Mirrors Termux:API's primary communication channel exactly:
 *   - QUIK is signed with the SAME key as Termux and declares the SAME
 *     android:sharedUserId ("com.termux"), so both apps run as one Linux uid.
 *   - A resident LocalServerSocket listens on an abstract address. Only peers
 *     whose uid equals our own uid are accepted -- this is precisely what
 *     Termux:API's SocketListener does (getPeerCredentials().getUid()).
 *   - The Termux side connects with socat ABSTRACT-CONNECT, sends one command
 *     line, and reads the JSON result back on the same connection.
 *
 * Because the earlier "Permission denied" came from a cross-uid SELinux
 * boundary (untrusted_app_27 -> untrusted_app_25), running both apps under one
 * uid removes that boundary entirely -- no root, no Termux:API needed.
 *
 * Command set: ping / mute / unmute / mute_status / list [n] /
 *              delete <threadId> <id1,id2,...> /
 *              read|unread <threadId,...> / unread_count / debuglog [clear]
 * Every command is prefixed with a shared token: "<token> <command> ...".
 */
package dev.octoshrimpy.quik.receiver

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import dev.octoshrimpy.quik.debug.DebugLog
import dev.octoshrimpy.quik.interactor.DeleteMessages
import dev.octoshrimpy.quik.interactor.MarkRead
import dev.octoshrimpy.quik.interactor.MarkUnread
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
    @Inject lateinit var markRead: MarkRead
    @Inject lateinit var markUnread: MarkUnread

    /** Called once from QKApplication.onCreate */
    fun start(context: Context) {
        val appContext = context.applicationContext
        Thread {
            try {
                val server = LocalServerSocket(LISTEN_ADDRESS)
                // With sharedUserId=com.termux + the Termux signing key, Termux
                // runs under exactly this uid. Unrelated apps do not.
                val myUid = appContext.applicationInfo.uid
                Timber.i("TermuxBridge listening on $LISTEN_ADDRESS (uid=$myUid)")
                while (true) {
                    handle(appContext, myUid, server.accept())
                }
            } catch (e: Throwable) {
                Timber.w(e, "TermuxBridge server stopped")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun handle(context: Context, myUid: Int, conn: LocalSocket) {
        DebugLog.log("BRIDGE", "=== NEW CONNECTION ACCEPTED ===")
        try {
            conn.use { c ->
                // Termux:API-style auth: accept only connections from our own uid.
                if (c.peerCredentials.uid != myUid) {
                    Timber.w("TermuxBridge rejected uid=${c.peerCredentials.uid}")
                    return
                }
                val input = c.inputStream
                val out = c.outputStream

                val sb = StringBuilder()
                while (true) {
                    val b = input.read()
                    if (b == -1 || b == NEWLINE) break
                    sb.append(b.toChar())
                }
                val argv = sb.toString().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                DebugLog.log("BRIDGE", "CMD RECV: $argv")
                val result = if (argv.isEmpty() || argv[0] != TOKEN) {
                    errorJson("bad token")
                } else {
                    doCommand(argv.drop(1))
                }
                DebugLog.log("BRIDGE", "CMD REPLY: $result")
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
            "read" -> doMarkRead(argv, read = true)
            "unread" -> doMarkRead(argv, read = false)
            "unread_count" -> unreadCount()
            "debuglog" -> {
                if (argv.getOrNull(1) == "clear") {
                    DebugLog.clear()
                    JSONObject().put("ok", true).put("cleared", true).toString()
                } else {
                    JSONObject().put("ok", true).put("log", DebugLog.readAll()).toString()
                }
            }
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
                obj.put("read", m.read)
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

    /** Mark conversations read/unread. Usage: read|unread <threadId,...> */
    private fun doMarkRead(argv: List<String>, read: Boolean): String {
        val threadIds = argv.getOrNull(1)
            ?.split(",")
            ?.mapNotNull { it.trim().toLongOrNull() }
            ?: emptyList()
        DebugLog.log("BRIDGE", "doMarkRead read=$read threads=$threadIds argv=$argv", stack = true)
        if (threadIds.isEmpty()) {
            return errorJson("usage: ${argv[0]} <threadId,...>")
        }
        val latch = CountDownLatch(1)
        val result = JSONObject()
        val callback = { DebugLog.log("BRIDGE", "execute onComplete read=$read"); result.put("ok", true).put("changed", threadIds.size); latch.countDown() }
        DebugLog.log("BRIDGE", "calling execute read=$read (${if(read) "markRead" else "markUnread"})")
        if (read) markRead.execute(threadIds, callback) else markUnread.execute(threadIds, callback)
        DebugLog.log("BRIDGE", "execute returned read=$read")
        try {
            latch.await(10, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return if (result.has("ok")) result.toString() else errorJson("mark read/unread timeout")
    }

    /** Total unread message count (QUIK's own count). */
    private fun unreadCount(): String {
        return try {
            val realm = Realm.getDefaultInstance()
            val n = realm.where(Message::class.java)
                .`in`("type", arrayOf(Message.TYPE_SMS, Message.TYPE_MMS))
                .equalTo("read", false)
                .count()
            realm.close()
            JSONObject().put("ok", true).put("count", n).toString()
        } catch (e: Throwable) {
            Timber.w(e, "quik unread_count failed")
            errorJson("unread_count failed: ${e.message}")
        }
    }

    private fun errorJson(message: String) =
        JSONObject().put("ok", false).put("error", message).toString()

    companion object {
        private const val LISTEN_ADDRESS = "dev.octoshrimpy.quik://listen"
        private const val TOKEN = "quik-tmx-2026x7k"
        private const val NEWLINE = 10
        private const val DEFAULT_LIMIT = 10
        private const val MAX_LIMIT = 100
        private const val MAX_BODY = 200
    }
}
