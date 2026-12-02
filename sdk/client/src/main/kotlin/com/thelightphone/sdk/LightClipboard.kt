package com.thelightphone.sdk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

class LightClipboard internal constructor(private val context: Context) {
    fun copyText(label: String, text: String) {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
