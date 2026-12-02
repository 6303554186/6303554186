package com.kidguard.child.bridge

import android.content.Context
import android.webkit.JavascriptInterface
import android.widget.Toast

class KidGuardBridge(private val context: Context) {
    val logs = mutableListOf<String>()

    @JavascriptInterface
    fun syncAppUsage(data: String) {
        logs.add("AppUsage: $data")
        Toast.makeText(context, "App usage synced", Toast.LENGTH_SHORT).show()
    }

    @JavascriptInterface
    fun syncCallLogs(data: String) {
        logs.add("CallLog: $data")
        Toast.makeText(context, "Call logs synced", Toast.LENGTH_SHORT).show()
    }
}
