package com.arbdevai.devmcp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.arbdevai.devmcp.core.ServerState
import com.arbdevai.devmcp.core.Settings

/** Autostart setelah boot, hanya bila setting autostart aktif (default mati). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val settings = Settings(context)
        if (!settings.autostart) return
        if (settings.mcpToken.isEmpty()) {
            ServerState.log("autostart dilewati: token MCP kosong")
            return
        }
        ServerState.log("autostart setelah boot")
        DevMcpService.start(context)
    }
}
