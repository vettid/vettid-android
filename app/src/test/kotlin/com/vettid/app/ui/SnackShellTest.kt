package com.vettid.app.ui

import com.vettid.app.di.AppModule
import com.vettid.core.data.items.SnackLinkInbox
import com.vettid.feature.items.SnackImportRoute
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Scan to add items in the shell: the indicator stays off its screen, and a wipe drops a waiting link. */
class SnackShellTest {
    @Test
    fun theIndicatorIsHiddenOnScanToAdd() {
        assertTrue(SnackImportRoute::class in INDICATOR_HIDDEN_ON)
    }

    /** The hook is in the wipe's multibound set (`@IntoSet`), not only a function. */
    @Test
    fun theWipeHookIsBoundIntoTheSet() {
        val m = AppModule::class.java.getMethod("snackLinkWipeHook", SnackLinkInbox::class.java)
        assertTrue(m.isAnnotationPresent(dagger.multibindings.IntoSet::class.java))
        assertTrue(m.isAnnotationPresent(dagger.Provides::class.java))
    }

    @Test
    fun aWipeDropsAWaitingLink() = runBlocking {
        val inbox = SnackLinkInbox { 0L }
        inbox.offer("vettid://add-items#c1.k1")
        AppModule.snackLinkWipeHook(inbox).run()
        assertNull(inbox.link.value)
        assertNull(inbox.take())
    }
}
