package com.ainscel.ainsmail.ui.detail

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

/** 邮件里的链接交给系统浏览器，不在应用内打开。 */
internal fun openExternalLink(context: Context, url: String) {
    if (!isReadingLink(url)) return
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (error: ActivityNotFoundException) {
        Log.w(TAG, "open ${error.javaClass.simpleName}")
    }
}

private const val TAG = "AinsmailRead"
