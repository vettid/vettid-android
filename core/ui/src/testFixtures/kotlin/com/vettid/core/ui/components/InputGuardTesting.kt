package com.vettid.core.ui.components

/**
 * Tests only (GC #20071; test fixtures, never in the app): a shell window that opened and whose content never runs, so that
 * the check's bound on the wait ([WINDOW_WAIT_MS]) can be held to. The call returned is the window's end.
 */
fun InputGuard.openWindowThatNeverShows(): () -> Unit {
    val report = WindowReport(this)
    report.opening()
    return report::ready
}
