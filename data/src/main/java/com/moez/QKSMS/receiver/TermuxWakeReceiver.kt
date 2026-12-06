/*
 * Wakes QUIK just enough to open the Termux bridge socket.
 *
 * Mirrors Termux:API's own mechanism: its command client first tries the
 * local socket, and on "connection refused" it sends an explicit broadcast
 * that brings the (dead) app process back up. QKApplication.onCreate() then
 * starts TermuxBridgeServer, and the client reconnects. That is exactly why
 * Termux:API works without ever tapping its launcher icon.
 *
 * exported=false is fine here: QUIK shares uid "com.termux" with Termux, so
 * Termux's explicit broadcast reaches this receiver.
 */
package dev.octoshrimpy.quik.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

class TermuxWakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        // Keep the process alive briefly so the socket server can bind and
        // the Termux client has time to reconnect (app boot can take ~1s).
        val pending = goAsync()
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                pending.finish()
            } catch (_: Throwable) {
            }
        }, 3000)
    }
}
