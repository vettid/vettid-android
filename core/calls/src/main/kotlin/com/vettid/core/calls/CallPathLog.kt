package com.vettid.core.calls

/**
 * (CALLS-PLAN §7 C5: "the share of calls that needed TURN … the app records direct or relayed per call, locally") One
 * call that connected, as its path was when it ended: direct between the two phones, through a relay, or not said by
 * the stack, and why, as far as the candidate pair in use tells it. Types only: no call id, connection, name, address
 * or time.
 */
data class CallPathRecord(
    /** The last path the stack reported: true through a TURN server, false direct, null never said. */
    val relayed: Boolean?,
    /** This phone's end of the last candidate pair in use; null before one was reported. */
    val local: CandidateInfo? = null,
    /** The other phone's end of it. */
    val remote: CandidateInfo? = null,
    /** The test switch [MediaConfig.relayOnly] was on for this call: relayed because this phone was made to. */
    val relayOnly: Boolean = false,
    /**
     * The stack reported both a direct and a relayed path during the call: an early switch while the pair is still being
     * chosen counts as much as a network change or an ICE restart later on.
     */
    val changed: Boolean = false,
    /** True for a call this phone placed, false for one it answered, null when not said (a record from before). */
    val outgoing: Boolean? = null,
) {
    /** `direct`, `relayed` or `unknown`. */
    val path: String get() = when (relayed) {
        true -> "relayed"
        false -> "direct"
        null -> "unknown"
    }

    /**
     * Why it went that way, as far as the pair tells it: `forced` (this phone's [relayOnly]), `this side`, `other side`
     * or `both sides` (whose end of the pair is a relay candidate), `host`, `srflx` or `prflx` (the direct pair's
     * kind: the same network, or through NAT), or `-` when the stack never said.
     */
    val reason: String get() = when {
        relayed == null -> "-"
        relayed && relayOnly -> "forced"
        relayed -> when {
            local?.relayed == true && remote?.relayed == true -> "both sides"
            local?.relayed == true -> "this side"
            remote?.relayed == true -> "other side"
            else -> "-"
        }
        else -> directKind(local, remote)
    }

    /** One line for the call test screen: `relayed (this side; relay / udp / cellular | host / udp)`. */
    override fun toString(): String {
        val pair = if (local == null && remote == null) "" else "; ${local ?: "-"} | ${remote ?: "-"}"
        val more = if (changed) "; changed" else ""
        val way = when (outgoing) {
            true -> "out "
            false -> "in "
            null -> ""
        }
        return "$way$path ($reason$pair$more)"
    }

    /** One line of [CallPathLog]'s stored form; [decode] reads it back. */
    fun encode(): String = listOf(
        path,
        local?.let(::encodeEnd).orEmpty(),
        remote?.let(::encodeEnd).orEmpty(),
        if (relayOnly) FORCED else "",
        if (changed) CHANGED else "",
        when (outgoing) {
            true -> OUT
            false -> IN
            null -> ""
        },
    ).joinToString(SEP)

    companion object {
        private const val SEP = "|"
        private const val END_SEP = ","
        private const val FORCED = "forced"
        private const val CHANGED = "changed"
        private const val FIELDS = 6
        private const val OUTGOING_AT = 5
        private const val OUT = "out"
        private const val IN = "in"
        private const val LOCAL = 1
        private const val REMOTE = 2
        private const val FORCED_AT = 3
        private const val CHANGED_AT = 4
        private const val RELAYED = "relayed"
        private const val UNKNOWN = "unknown"
        private val PATHS = setOf(RELAYED, "direct", UNKNOWN)
        private const val END_FIELDS = 3
        private const val MAX_FIELD = 16
        private val UNSAFE = Regex("[^a-z0-9-]")

        /** A candidate's type, protocol and network as the stack names them; anything else is dropped, never stored. */
        private fun clean(s: String): String = s.lowercase(java.util.Locale.ROOT).replace(UNSAFE, "").take(MAX_FIELD)

        private fun encodeEnd(c: CandidateInfo) = listOf(c.type, c.protocol, c.network).joinToString(END_SEP, transform = ::clean)

        private fun decodeEnd(s: String): CandidateInfo? {
            if (s.isEmpty()) return null
            val f = s.split(END_SEP)
            return if (f.size == END_FIELDS) CandidateInfo(clean(f[0]), clean(f[1]), clean(f[2])) else null
        }

        private fun directKind(local: CandidateInfo?, remote: CandidateInfo?): String {
            val kinds = listOfNotNull(local?.type, remote?.type).filter { it.isNotEmpty() }
            return when {
                kinds.isEmpty() -> "-"
                "prflx" in kinds -> "prflx"
                "srflx" in kinds -> "srflx"
                else -> kinds.first()
            }
        }

        /** A line [encode] wrote; null for anything else (a line from another version is dropped, not guessed at). */
        fun decode(line: String): CallPathRecord? {
            val f = line.split(SEP)
            val path = f.firstOrNull()
            if (f.size != FIELDS || path !in PATHS) return null
            val relayed = if (path == UNKNOWN) null else path == RELAYED
            val outgoing = when (f[OUTGOING_AT]) {
                OUT -> true
                IN -> false
                else -> null
            }
            return CallPathRecord(
                relayed, decodeEnd(f[LOCAL]), decodeEnd(f[REMOTE]), f[FORCED_AT] == FORCED, f[CHANGED_AT] == CHANGED, outgoing,
            )
        }
    }
}

/**
 * Where a call-test build keeps its [CallPathRecord]s across restarts, on this phone only (call-test builds only, as
 * [CallMachine]'s tap-to-ring times are: owner b, GC #18855). The local wipe removes it with the app's other data.
 */
interface CallPathLog {
    /** The kept records, oldest first; empty when none, or when the stored form cannot be read. */
    fun read(): List<CallPathRecord>

    /** Replaces the kept records. */
    fun write(records: List<CallPathRecord>)

    companion object {
        /** Records kept: the plan's 50 calls with room for several rounds. */
        const val KEPT = 200

        /** The stored form: one [CallPathRecord.encode] line per call, oldest first. */
        fun encode(records: List<CallPathRecord>): String = records.joinToString("\n") { it.encode() }

        /** Reads [encode]'s form; a line that does not parse is skipped. */
        fun decode(text: String?): List<CallPathRecord> =
            text.orEmpty().lineSequence().filter { it.isNotEmpty() }.mapNotNull(CallPathRecord::decode).toList()
    }
}
