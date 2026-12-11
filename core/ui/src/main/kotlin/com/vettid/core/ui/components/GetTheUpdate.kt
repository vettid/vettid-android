package com.vettid.core.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import com.vettid.core.ui.R
import com.vettid.core.ui.theme.Spacing

/**
 * "Get the update" (ANDROID-PLAN 0.1.153 §4 "The release log check", "Messages"): opens this build's update source, an
 * address built into the build (`UpdateSource` in `:core:data`), in the app the system picks for it.
 */
fun interface UpdateLink {
    /** Opens the address; null when an app took it, else the address that no app could open. */
    fun open(): String?
}

/** The app's [UpdateLink]; without one (a test, a preview) [GetTheUpdate] shows nothing. */
val LocalUpdateLink = staticCompositionLocalOf<UpdateLink?> { null }

/**
 * The button under `release_log_update_app`, wherever that message is shown. When no app can open the address, the
 * message and the button stay, and a notice under them names it (`release_log_update_app_open_failed`).
 */
@Composable
fun GetTheUpdate(modifier: Modifier = Modifier) {
    val link = LocalUpdateLink.current ?: return
    var notOpened by remember(link) { mutableStateOf<String?>(null) }
    Column(modifier) {
        SecondaryButton(
            stringResource(R.string.release_log_update_app_link),
            onClick = { notOpened = link.open() },
            modifier = Modifier.testTag("get_the_update"),
        )
        notOpened?.let {
            Spacer(Modifier.height(Spacing.s))
            NoticeCard(
                NoticeKind.WARNING,
                "",
                stringResource(R.string.release_log_update_app_open_failed, it),
                modifier = Modifier.testTag("get_the_update_failed"),
                announce = LiveRegionMode.Polite,
            )
        }
    }
}
