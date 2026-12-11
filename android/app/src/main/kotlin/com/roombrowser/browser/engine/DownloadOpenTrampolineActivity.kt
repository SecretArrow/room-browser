package com.roombrowser.browser.engine

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * The trampoline that makes the download notification's "Open" and "Share"
 * buttons work at all, from any state of the app.
 *
 * WHY AN ACTIVITY, NOT THE BROADCAST. [DownloadActionReceiver] routes Pause /
 * Resume / Cancel / Retry correctly because those are engine-side state
 * changes a broadcast is allowed to make. Open and Share are different: they
 * must START an activity, and a broadcast receiver may only do that under the
 * Android 10+ background-launch restriction — from a notification it is the
 * NOTIFICATION ACTION that may start an activity, and only when the
 * PendingIntent itself is an activity PendingIntent. The old broadcast route
 * swallowed the SecurityException in `runCatching`, so tapping "Open" on a
 * finished download from the shade did nothing at all.
 *
 * WHY A SEPARATE, EMPTY ACTIVITY. It has no layout and finishes the moment it
 * has forwarded the intent: it exists so the SYSTEM can put something in the
 * foreground (this activity, now legally allowed to start others), and so the
 * chooser that follows does not stack on a browser instance whose profile the
 * engine cannot know. It lives in the ':browser' process next to the engine
 * whose rows it reads.
 *
 * WHAT IT DOES NOT DO. It does not touch DownloadEngine state: Open and Share
 * only read the row (already-COMPLETED, checked in [DownloadEngine.open] and
 * [DownloadEngine.share]) and hand the resolved intent to the system.
 */
class DownloadOpenTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getLongExtra(EXTRA_ID, -1L)
        val action = intent.getStringExtra(EXTRA_ACTION)
        val engine = DownloadEngine.current
        when (action) {
            ACTION_OPEN -> engine?.open(id)
            ACTION_SHARE -> engine?.share(id)
        }
        finish()
    }

    companion object {
        /** The download row a trampoline intent acts on. */
        const val EXTRA_ID = "id"

        /** What to do with that row: [ACTION_OPEN] or [ACTION_SHARE]. */
        const val EXTRA_ACTION = "action"

        const val ACTION_OPEN = "open"
        const val ACTION_SHARE = "share"
    }
}
