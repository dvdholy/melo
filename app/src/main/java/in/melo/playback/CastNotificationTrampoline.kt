/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.playback

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Opened by the Cast media notification. The framework starts its target with a fresh task stack,
 * which would recreate Melo and lose the running cast session's state; this activity lives in a
 * task of its own and brings Melo's existing task to the front instead.
 */
class CastNotificationTrampoline : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            ?.let(::startActivity)
        finish()
    }
}
