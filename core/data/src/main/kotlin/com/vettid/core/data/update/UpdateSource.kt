package com.vettid.core.data.update

import com.vettid.core.data.Endpoints

/**
 * Where "Get the update" opens (ANDROID-PLAN 0.1.153 §4 "The release log check", "Messages"): an address built into the
 * build, never fetched. Every staging build opens its channel's download page whatever installed it; a production build
 * installed by an F-Droid client ([FDROID_CLIENTS]) opens VettID's F-Droid page; any other production build (another
 * installer, none recorded, or the lookup failing) opens VettID's download page. There is no Play branch.
 */
object UpdateSource {
    /** `installingPackageName` of an install by an F-Droid client. */
    val FDROID_CLIENTS = setOf("org.fdroid.fdroid", "org.fdroid.basic")

    /** The address for a build of [endpoints], [installer] being `getInstallSourceInfo(packageName).installingPackageName`. */
    fun address(endpoints: Endpoints, installer: () -> String?): String {
        val fdroid = endpoints.updateFdroid ?: return endpoints.updateDirect
        val by = try {
            installer()
        } catch (_: Exception) {
            null
        }
        return if (by in FDROID_CLIENTS) fdroid else endpoints.updateDirect
    }
}
