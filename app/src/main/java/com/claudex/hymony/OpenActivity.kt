package com.claudex.hymony

import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/** Opens received files from a notification and removes it, which its buttons do not do by themselves. */
class OpenActivity : Activity() {
    companion object {
        private const val NAME = "name"
        fun intent(context: Context, transfer: Transfer): Intent = Intent(context, OpenActivity::class.java).apply {
            transfer.shown?.let { setData(it.uri).putExtra(NAME, it.name) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        (application as Hymony).transfers.dismiss()
        // The notification may be older than this process, which then has no transfer to dismiss.
        getSystemService(NotificationManager::class.java).cancel(RESULT)
        val saved = intent.data?.let { Saved(it, intent.getStringExtra(NAME)!!) }
        try {
            startActivity(viewer(this, saved).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "没有可以打开它的应用", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
