/*
 * Termux bridge receiver for QUIK.
 *
 * Protocol (mirrors the Termux:API pattern, no Termux:API / root / signature needed):
 *   am broadcast --user 0 -n dev.octoshrimpy.quik/.receiver.TermuxBridgeReceiver \
 *     -a dev.octoshrimpy.quik.action.TERMUX \
 *     --es token <shared-secret> --es command "list 10" --es socket_output <abstract-socket-name>
 *
 * Results are written back through the abstract LocalSocket and printed by the
 * Termux shell helper. All replies are JSON objects; errors are {"ok":false,"error":...}.
 */
package dev.octoshrimpy.quik.receiver

import android.content.BroadcastReceiver
import android.content.BroadcastReceiver.PendingResult
import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import dagger.android.AndroidInjection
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
import javax.inject.Inject

class TermuxBridgeReceiver : BroadcastReceiver() {

    @Inject lateinit var prefs: Preferences
    @Inject lateinit var deleteMessages: DeleteMessages

    override fun onReceive(context: Context, intent: Intent) {
        AndroidInjection.inject(this, context)

        val pendingResult = goAsync()
        val command = intent.getStringExtra("command")
        val socket = intent.getStringExtra("socket_output")
        val token = intent.getStringExtra("token")

        if (token != BRIDGE_TOKEN) {
            reply(socket, errorJson("bad token"))
            pendingResult.finish()
            return
        }
        if (command == null) {
            reply(socket, errorJson("no command"))
            pendingResult.finish()
            return
        }

        val argv = command.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (argv.isEmpty()) {
            reply(socket, errorJson("empty command"))
            pendingResult.finish()
            return
        }
        when (argv[0]) {
            "ping" -> {
                reply(socket, JSONObject().put("ok", true).put("pong", true).toString())
                pendingResult.finish()
            }
            "mute" -> {
                prefs.muteAll.set(true)
                reply(socket, JSONObject().put("ok", true).put("muted", true).toString())
                pendingResult.finish()
            }
            "unmute" -> {
                prefs.muteAll.set(false)
                reply(socket, JSONObject().put("ok", true).put("muted", false).toString())
                pendingResult.finish()
            }
            "mute_status" -> {
                reply(socket, JSONObject().put("ok", true).put("muted", prefs.muteAll.get()).toString())
                pendingResult.finish()
            }
            "list" -> {
                reply(socket, listMessages(argv.getOrNull(1)?.toIntOrNull() ?: DEFAULT_LIMIT))
                pendingResult.finish()
            }
            "delete" -> doDelete(argv, socket, pendingResult)
            else -> {
                reply(socket, errorJson("unknown command: ${argv[0]}"))
                pendingResult.finish()
            }
        }
    }

    /**
     * List messages from QUIK's own database, returning QUIK's primary-key ids so a
     * later "delete" can target them precisely.
     */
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
                obj.put("id", m.id)                 // QUIK primary key — used for precise delete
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

    /**
     * Delete specific messages by QUIK id. Usage: delete <threadId> <id1,id2,...>
     */
    private fun doDelete(argv: List<String>, socket: String?, pendingResult: PendingResult) {
        val threadId = argv.getOrNull(1)?.toLongOrNull()
        val ids = argv.getOrNull(2)
            ?.split(",")
            ?.mapNotNull { it.trim().toLongOrNull() }
            ?: emptyList()

        if (threadId == null || ids.isEmpty()) {
            reply(socket, errorJson("usage: delete <threadId> <id1,id2,...>"))
            pendingResult.finish()
            return
        }

        deleteMessages.execute(DeleteMessages.Params(ids, threadId)) {
            reply(socket, JSONObject().put("ok", true).put("deleted", ids.size).toString())
            pendingResult.finish()
        }
    }

    private fun reply(socket: String?, result: String) {
        if (socket.isNullOrBlank()) return
        try {
            val s = LocalSocket()
            s.connect(LocalSocketAddress(socket, LocalSocketAddress.Namespace.ABSTRACT))
            s.outputStream.write(result.toByteArray(Charsets.UTF_8))
            s.outputStream.flush()
            s.close()
        } catch (e: Throwable) {
            Timber.w(e, "quik reply failed")
        }
    }

    private fun errorJson(message: String) =
        JSONObject().put("ok", false).put("error", message).toString()

    companion object {
        private const val BRIDGE_TOKEN = "quik-tmx-2026x7k"
        private const val DEFAULT_LIMIT = 10
        private const val MAX_LIMIT = 100
        private const val MAX_BODY = 200
    }
}
