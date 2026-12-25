package com.salesfinder.app.debug

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Base64

/**
 * Debug builds only. Sets the clipboard from the PC:
 *   adb shell am broadcast -a com.salesfinder.app.debug.SET_CLIPBOARD -n com.salesfinder.app/.debug.ClipboardReceiver --es b64 <base64 UTF-8 text>
 */
class ClipboardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val b64 = intent.getStringExtra("b64") ?: return
        val text = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("test", text))
        resultData = "ok ${text.length} chars"
    }
}
