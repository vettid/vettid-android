package com.vettid.core.calls

/**
 * ("Nonce uniqueness of video", VAULT-MESSAGING 0.98.0 §10.10) The video SSRCs of this device's own senders in a call, checked
 * on each local description before it is applied or announced: a new video sender's SSRC is one video was never sent under
 * in this call, and the current sender keeps its own. Otherwise the call ends as not encrypted.
 *
 * A sender is known by its section's `mid`, not its id: the stack names a sender after its track, so a sender made again
 * after a drop has the same id; a re-added section takes a new `mid` (the lead, GC #21779). The SSRC is the primary one: the
 * first of an `a=ssrc-group:FID`, or else the first `a=ssrc` of the open video section. An open video section without one,
 * or without a `mid`, fails closed.
 */
internal class VideoSsrcs {
    private val used = mutableSetOf<Long>()
    private var current: Pair<String, Long>? = null

    /** The sender as the last committed description had it ([begin]), restored by [undo]. */
    private var committed: Pair<String, Long>? = null

    /**
     * (GC #21848 item 7) An update begins: the current sender is noted, so that a description later rolled back or never
     * committed does not stay the current one. [used] keeps every SSRC checked, whatever comes of it.
     */
    fun begin() {
        committed = current
    }

    /** The update's description was rolled back or dropped: the sender is again the one before it. */
    fun undo() {
        current = committed
    }

    /** Checks local description [sdp]; throws [MediaNotEncryptedException] if it breaks the rule, records it otherwise. */
    fun check(sdp: String) {
        val section = openVideo(sdp)
        if (section == null) {
            current = null // no video sent now: the next sender is a new one
            return
        }
        val mid = attr(section, "mid")
        val ssrc = primarySsrc(section)
        val now = current
        val sameSender = now != null && now.first == mid
        val wrong = when {
            mid == null -> "a video section without a mid"
            ssrc == null -> "a video sender without an SSRC"
            sameSender && now?.second != ssrc -> "a video sender changed its SSRC"
            !sameSender && ssrc in used -> "a video sender reuses an SSRC"
            else -> null
        }
        if (wrong != null || mid == null || ssrc == null) throw MediaNotEncryptedException(wrong ?: "a video sender without an SSRC")
        used += ssrc
        current = mid to ssrc
    }

    companion object {
        /** The lines of the first open (`port` not 0) video section of [sdp], or null. */
        internal fun openVideo(sdp: String): List<String>? {
            val lines = sdp.split("\r\n", "\n").filter { it.isNotEmpty() }
            var i = 0
            while (i < lines.size) {
                val l = lines[i]
                if (l.startsWith("m=video ")) {
                    val end = (i + 1 until lines.size).firstOrNull { lines[it].startsWith("m=") } ?: lines.size
                    val port = l.removePrefix("m=video ").substringBefore(' ').toIntOrNull()
                    if (port != null && port != 0) return lines.subList(i, end)
                    i = end
                    continue
                }
                i++
            }
            return null
        }

        private fun attr(section: List<String>, name: String): String? =
            section.firstOrNull { it.startsWith("a=$name:") }?.removePrefix("a=$name:")?.trim()?.takeIf { it.isNotEmpty() }

        /** The first SSRC of the FID group, else the first `a=ssrc`. */
        internal fun primarySsrc(section: List<String>): Long? {
            section.firstOrNull { it.startsWith("a=ssrc-group:FID ") }?.let { g ->
                return g.removePrefix("a=ssrc-group:FID ").trim().split(' ').firstOrNull()?.toLongOrNull()
            }
            return section.firstOrNull { it.startsWith("a=ssrc:") }?.removePrefix("a=ssrc:")?.substringBefore(' ')?.toLongOrNull()
        }
    }
}
