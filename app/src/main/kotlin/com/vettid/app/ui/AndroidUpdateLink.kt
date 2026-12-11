package com.vettid.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.vettid.core.data.Endpoints
import com.vettid.core.data.update.UpdateSource
import com.vettid.core.ui.components.UpdateLink

/**
 * "Get the update" on this phone (ANDROID-PLAN 0.1.153 §4): the address of [UpdateSource] for this build's [endpoints], by
 * the installer the system recorded for it, opened with ACTION_VIEW in the app the system picks.
 */
class AndroidUpdateLink(private val context: Context, private val endpoints: Endpoints) : UpdateLink {
    override fun open(): String? {
        val address = UpdateSource.address(endpoints) {
            context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        }
        return try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE))
            null
        } catch (_: ActivityNotFoundException) {
            address
        } catch (_: SecurityException) {
            // The app that would open it needs a permission, or a policy (a work profile) refuses it: not opened.
            address
        }
    }
}
