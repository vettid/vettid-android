package com.vettid.core.calls

import com.vettid.core.vault.CallCandidate

/**
 * (C4) ICE credentials across an ICE restart. After a restart the other device's new candidates (its new `ufrag`) can
 * arrive before the `call.update` that carries its new description: the stack would drop them, since they match no
 * remote description yet. They are kept ([Held]) and added once a remote description with their `ufrag` is applied.
 */
internal object IceUfrags {
    /** At most this many candidates are kept for a description not applied yet; the oldest go first. */
    const val MAX_HELD = 64

    private val CANDIDATE_UFRAG = Regex("""(?:^|\s)ufrag\s+(\S+)""")
    private val SDP_UFRAG = Regex("""(?m)^a=ice-ufrag:(\S+)""")

    /** The `ufrag` a candidate line names (libwebrtc writes it), or null when it names none. */
    fun ofCandidate(candidate: String): String? = CANDIDATE_UFRAG.find(candidate)?.groupValues?.get(1)

    /** The ICE `ufrag`s of a description (one per section; with BUNDLE, the same on each). */
    fun ofSdp(sdp: String): Set<String> = SDP_UFRAG.findAll(sdp).map { it.groupValues[1] }.toSet()

    /** Candidates kept for a remote description not applied yet. Not thread-safe: the engine's worker uses it. */
    class Held {
        private val held = ArrayDeque<CallCandidate>()

        /**
         * Of [candidates], those to add now against a remote description with [remote] ufrags: a candidate naming no
         * `ufrag`, or one of [remote]. The others are kept.
         */
        fun take(candidates: List<CallCandidate>, remote: Set<String>): List<CallCandidate> =
            candidates.filter { c ->
                val u = ofCandidate(c.candidate)
                if (u == null || u in remote) {
                    true
                } else {
                    held.addLast(c)
                    while (held.size > MAX_HELD) held.removeFirst()
                    false
                }
            }

        /** After a new remote description: the kept candidates that now match it (removed from the kept ones). */
        fun release(remote: Set<String>): List<CallCandidate> {
            val now = held.filter { c -> ofCandidate(c.candidate)?.let { it in remote } == true }
            held.removeAll(now.toSet())
            return now
        }

        fun clear() = held.clear()

        val size: Int get() = held.size
    }
}
