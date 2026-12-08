package ai.openclaw.companion.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            // Only restart on boot if the user previously turned the service on
            if (!ClawForegroundService.isServiceEnabled(context)) {
                return
            }
            val serviceIntent = Intent(context, ClawForegroundService::class.java)
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            } catch (_: Exception) {
                // Guard against OEM / Android 14+ background foreground-service restrictions on boot
            }
        }
    }
}
