/*
 * Temporary diagnostic logger for the notification-loop investigation.
 * Writes to the app's PRIVATE files dir (no SAF / permission / preference
 * needed), records caller stacks, and self-trims so it cannot grow forever.
 *
 * Remove this whole class and its call sites once the bug is fixed.
 */
package dev.octoshrimpy.quik.debug

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DebugLog {
    private const val FILE_NAME = "quik-notif-debug.log"
    private const val MAX_BYTES = 512 * 1024
    private const val KEEP_LINES = 2000
    private const val TAG = "NOTIFDBG"

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
    private var file: File? = null
    private val lock = Any()

    /** Call once from QKApplication.onCreate (before anything can log). */
    fun init(context: Context) {
        file = File(context.filesDir, FILE_NAME)
        log("init", "debug log ready at ${file?.absolutePath}")
    }

    /** Append one line. Set [stack] to include the QUIK call sites that led here. */
    fun log(label: String, msg: String, stack: Boolean = false) {
        val f = file ?: return
        synchronized(lock) {
            try {
                val sb = StringBuilder()
                sb.append(fmt.format(Date())).append(' ').append(TAG).append(' ')
                    .append('[').append(Thread.currentThread().name).append(']')
                    .append(' ').append(label).append(": ").append(msg).append('\n')
                if (stack) {
                    for (e in Thread.currentThread().stackTrace) {
                        val s = e.toString()
                        if (s.contains("dev.octoshrimpy.quik")) {
                            sb.append("      at ").append(s).append('\n')
                        }
                    }
                }
                f.appendText(sb.toString())
                trim(f)
            } catch (t: Throwable) {
                // Never let logging break the app.
            }
        }
    }

    private fun trim(f: File) {
        try {
            if (f.length() > MAX_BYTES) {
                val keep = f.readLines().takeLast(KEEP_LINES)
                f.writeText(keep.joinToString("\n") + "\n")
            }
        } catch (t: Throwable) {
        }
    }

    /** Full log text, for the debuglog bridge command. */
    fun readAll(): String {
        val f = file ?: return "(DebugLog not initialized)"
        return synchronized(lock) {
            try {
                f.readText()
            } catch (t: Throwable) {
                "read error: ${t.message}"
            }
        }
    }

    fun clear() {
        val f = file ?: return
        synchronized(lock) {
            try {
                f.writeText("")
            } catch (t: Throwable) {
            }
        }
    }
}
