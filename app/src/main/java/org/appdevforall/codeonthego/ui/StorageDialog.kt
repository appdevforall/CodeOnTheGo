package org.appdevforall.codeonthego.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.getMinimumStorageNeeded


fun Activity.showLowStorageDialog() {
    val appName = getString(R.string.app_name)
    val minSpace = getMinimumStorageNeeded()

    AlertDialog.Builder(this)
        .setTitle(R.string.err_insufficient_storage_title)
        .setMessage(getString(R.string.err_insufficient_storage_msg, appName, minSpace))
        .setCancelable(false)
        .setPositiveButton(getString(R.string.action_close_app, appName)) { _, _ ->
            finishAndRemoveTask()
        }
        .setNegativeButton(R.string.action_free_up_space) { _, _ ->
            val intent = Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            try {
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
            finishAffinity()
        }
        .show()
}
