package com.vettid.app.calls

import android.content.Context
import com.vettid.core.calls.CallPathLog
import com.vettid.core.calls.CallPathRecord

/**
 * (C5) A call-test build's [CallPathLog]: one private preferences file holding [CallPathLog.encode]'s lines (types only:
 * no call id, connection, name, address or time). The local wipe clears it with every other preferences file.
 */
internal class PrefsCallPathLog(context: Context) : CallPathLog {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun read(): List<CallPathRecord> = CallPathLog.decode(prefs.getString(KEY, null))

    override fun write(records: List<CallPathRecord>) {
        prefs.edit().putString(KEY, CallPathLog.encode(records)).apply()
    }

    private companion object {
        const val PREFS = "vettid_call_paths"
        const val KEY = "records"
    }
}
