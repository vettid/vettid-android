package com.vettid.core.calls

import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.CallCandidate
import com.vettid.core.vault.CallEvent
import com.vettid.core.vault.CallKeys
import com.vettid.core.vault.CallMessageException
import com.vettid.core.vault.CallUpdates
import com.vettid.core.vault.IncomingCall
import com.vettid.core.vault.OutgoingCall
import com.vettid.core.vault.UpdateWindow
import com.vettid.core.vault.VaultJson
import com.vettid.core.vault.VaultOpException
import com.vettid.core.vault.nothingSent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** Whether an offer may ring now: it rings, it is refused (counted), or this phone holds it back (not counted). */
internal enum class RingDecision { RING, REFUSE, HOLD_BACK }

/**
 * [CallSignalling] on the vault. **This is where a call's checks are asked for**: [CallMachine] trusts what comes
 * out of [events], so nothing reaches it that has not been through [CallGateway.incoming] or [CallGateway.accept]
 * (the signature, identity, SDP and suite checks of `CallApi`). The rules, each one line below:
 *
 * 1. An offer rings only if its connection is one the app knows, and it verifies against **that connection's
 *    identity as the app shows it** ([pinned]) and against the suites this device can do. Otherwise it is dropped:
 *    no ring, nothing sent ([refused] counts it).
 * 2. An answer is used only if it is for a call this device placed and verifies against the identity of the
 *    connection **that call was placed to**. Otherwise the call is over: [SignalEvent.AnswerRejected].
 * 3. Key material is this object's to destroy: an [OutgoingCall]'s ephemeral key when its call ends in any way (the
 *    vault's end, this device's, or the machine letting the call go: [drop]), [CallKeys] as soon as their copies are on
 *    their way to the engine.
 * 4. **Nothing that goes wrong with one event ends the listening.** Whatever a check or the vault client throws
 *    (not only a failed check: a locked vault, a relay error), the event is refused and counted, and the next one
 *    is handled.
 *
 * The only implementation of [CallSignalling] outside tests (the interface is internal to this module).
 */
@Suppress("TooManyFunctions") // one function per call message
internal class VaultCallSignalling(
    private val gateway: CallGateway,
    /** The fingerprint of the connection's pinned identity key, as its details show it; null for no such connection. */
    private val pinned: suspend (connectionId: String) -> String?,
    /** What this device's media engines can do ([MediaEngineFactory.suites]). */
    private val suites: List<MediaSuite>,
    /**
     * Reads the app's connections again. The list is in memory and is filled after the vault opens: the offer that
     * was waiting in the mailbox at unlock can be handled before it. So a connection that is not found is looked
     * for once more after this.
     */
    private val refreshConnections: suspend () -> Unit = {},
    /**
     * Whether an offer may ring now: the vault is open on this phone (asked for every offer; it may wait a moment
     * for an unlock that is just completing, and says false if none comes). The vault's events are listened to
     * from before the unlock is complete, so an offer can arrive in the moments before the app shows the open
     * vault: it rings only once it does, never over the unlock screen.
     */
    private val mayRing: suspend () -> RingDecision = { RingDecision.RING },
    /**
     * (C2) The connection's identity key as this device's vault gives it (`connection.get`), for a form 2 start: the
     * callee this device names in `m2`, fixed for the call (VAULT-MESSAGING 0.88.16). Null for no such connection.
     */
    private val peerKey: suspend (connectionId: String) -> ByteArray? = { null },
    /** (C2) Whether to call in form 2 and answer with keep-alives: the vault is C2, or not yet known to be older. */
    private val vaultIsC2: () -> Boolean = { true },
) : CallSignalling {
    override val formTwo: Boolean get() = vaultIsC2()

    private val lock = Any()
    private val placed = LinkedHashMap<String, OutgoingCall>()
    private val ringing = LinkedHashMap<String, IncomingCall>()

    /** (C4) Active form 2 calls: what their updates are checked against, and the connection (for its pinned key). */
    private val updatable = LinkedHashMap<String, Pair<CallUpdates, String>>()
    private val refusedFlow = MutableStateFlow(0)
    private val errorsFlow = MutableStateFlow(0)

    /** Calls being started whose id is not known here yet ([start] has not returned). */
    private var starting = 0

    /** Answers that arrived for no known call while one was being started: looked at again when it is. */
    private val heldAnswers = mutableListOf<CallEvent.Answer>()

    /**
     * Calls the vault ended while one was being started, that were not known here: its `call.end` (`busy`, say) can
     * arrive before its answer to `call.start` is read. [start] destroys such a call at once and keeps nothing of it
     * (rule 3); emptied when no start is in flight. Bounded by [MAX_KEPT]: with more unknown ends than that during one
     * start, the oldest is let go, and a call it named is placed after all; its key goes when the machine lets the call
     * go on the end it holds ([drop]).
     */
    private val endedEarly = LinkedHashSet<String>()

    /** For tests: how many answers are held and how many ended ids are remembered, now. */
    internal fun heldCounts(): Pair<Int, Int> = synchronized(lock) { heldAnswers.size to endedEarly.size }
    private val late = Channel<SignalEvent>(Channel.UNLIMITED)

    /** Offers and answers that did not pass their checks since the process started (diagnostics; no detail is kept). */
    val refused: StateFlow<Int> = refusedFlow.asStateFlow()

    /** Of those, the ones refused because something failed (the vault client, the relay), not because a check did. */
    val errors: StateFlow<Int> = errorsFlow.asStateFlow()

    override val events: Flow<SignalEvent> = merge(
        gateway.events.mapNotNull { e ->
            when (e) {
                is CallEvent.Offer -> offer(e)
                is CallEvent.Answer -> answer(e)
                is CallEvent.Ringing -> SignalEvent.Ringing(e.callId)
                is CallEvent.Ice -> SignalEvent.Ice(e.ice.callId, e.ice.candidates)
                is CallEvent.Ended -> {
                    forget(e.callId)
                    SignalEvent.End(e.callId, e.reason, e.supersededBy)
                }
                is CallEvent.Update -> update(e)
            }
        },
        late.receiveAsFlow(),
    )

    /**
     * The connection's identity, looked for a second time after the list has been read again (see
     * [refreshConnections]). The reading is given [REFRESH_MS] and no more: the events are handled in order, and a
     * slow vault must not hold the next ones (a hang-up, the candidates) behind one unknown connection.
     */
    private suspend fun identity(connectionId: String): String {
        pinned(connectionId)?.let { return it }
        withTimeoutOrNull(REFRESH_MS) { refreshConnections() }
        return pinned(connectionId) ?: throw CallMessageException("no such connection")
    }

    /** Rule 4: [e] is counted, and whether it was a check that refused or something that failed. */
    private fun count(e: Exception) {
        refusedFlow.update { it + 1 }
        if (e !is CallMessageException) errorsFlow.update { it + 1 }
    }

    /** Rule 1. */
    @Suppress("ReturnCount", "ThrowsCount") // one way each: refused (counted), held back (not counted), rung
    private suspend fun offer(e: CallEvent.Offer): SignalEvent.Offer? {
        val call = try {
            // No connection named, or the vault not open on this phone: no ring, counted as refused. Held back by the
            // owner check: no ring and not counted (nothing was wrong with the offer).
            val connectionId = e.connectionId ?: throw CallMessageException("not an offer to ring for")
            when (mayRing()) {
                RingDecision.RING -> Unit
                RingDecision.HOLD_BACK -> return null
                RingDecision.REFUSE -> throw CallMessageException("not an offer to ring for")
            }
            gateway.incoming(e.message, identity(connectionId), suites)
        } catch (x: CancellationException) {
            throw x
        } catch (@Suppress("TooGenericExceptionCaught") x: Exception) {
            count(x)
            return null
        }
        synchronized(lock) {
            ringing[call.callId] = call
            while (ringing.size > MAX_KEPT) ringing.remove(ringing.keys.first())
        }
        return SignalEvent.Offer(
            call.callId, call.connectionId, call.sdp, call.exp, call.ringFor, call.ice.servers, call.negotiated.chosen, call.formTwo,
            call.media,
        )
    }

    /** Rule 2. */
    private suspend fun answer(e: CallEvent.Answer): SignalEvent? {
        // Taken out under the lock: one answer is checked per call, and a duplicate finds nothing (it cannot end a
        // call another answer was accepted for).
        val call = synchronized(lock) {
            placed.remove(e.callId) ?: run {
                // The vault can pass the answer on before its answer to `call.start` has been read here.
                if (starting > 0 && heldAnswers.size < MAX_KEPT) heldAnswers += e
                null
            }
        } ?: return null
        return try {
            val accepted = gateway.accept(call, e.message, identity(call.connectionId))
            accepted.updates?.let { u -> synchronized(lock) { keepUpdatable(u, call.connectionId) } }
            SignalEvent.Answer(accepted.callId, accepted.sdp, handOver(accepted.keys), formTwo = accepted.updates != null)
        } catch (x: CancellationException) {
            throw x
        } catch (@Suppress("TooGenericExceptionCaught") x: Exception) {
            count(x)
            SignalEvent.AnswerRejected(call.callId)
        } finally {
            // Answered or refused, the ephemeral key has done its work (rule 3).
            call.destroy()
        }
    }

    /**
     * (C4) A `call.update` for an active form 2 call, checked against what the call was set up with; refused (counted,
     * dropped) otherwise. The `seq` and glare rules are the machine's.
     */
    @Suppress("ReturnCount") // no call id, a call that cannot be updated, a refusal
    private suspend fun update(e: CallEvent.Update): SignalEvent? {
        val callId = VaultJson.str(e.message.body, "call_id") ?: return null
        val (u, connectionId) = synchronized(lock) { updatable[callId] } ?: return null
        return try {
            SignalEvent.Update(gateway.updateIn(e.message, u, identity(connectionId)))
        } catch (x: CancellationException) {
            throw x
        } catch (@Suppress("TooGenericExceptionCaught") x: Exception) {
            count(x)
            null
        }
    }

    private fun updatableCall(callId: String): CallUpdates =
        synchronized(lock) { updatable[callId]?.first } ?: throw CallNotUpdatableException(callId)

    /**
     * (GC #21941 item 3) This device's own SDP against its media, checked here before anything goes: a failure is not
     * secure. The gateway's own refusals (a malformed vault reply, the SDP's size) stay ordinary failures.
     */
    private fun ownUpdateSdp(sdp: String, media: String) {
        try {
            com.vettid.core.crypto.call.CallMedia.requireSections(sdp, media, videoExisted = null)
        } catch (e: com.vettid.core.crypto.CryptoException) {
            throw CallSecurityException("call.update sdp", e)
        }
    }

    override suspend fun updateOffer(callId: String, seq: Int, media: String, sdp: String): UpdateWindow {
        val u = updatableCall(callId)
        ownUpdateSdp(sdp, media)
        return gateway.updateOffer(u, seq, media, sdp)
    }

    override suspend fun updateAnswer(callId: String, seq: Int, media: String, sdp: String, window: java.time.Duration) {
        val u = updatableCall(callId)
        ownUpdateSdp(sdp, media)
        gateway.updateAnswer(u, seq, media, sdp, window)
    }

    /** Tests: the copies a failed hand-over made, after it wiped them. */
    internal var handOverFailedForTest: (List<ByteArray>) -> Unit = {}

    /** Rule 3: copies for the engine (which wipes them), and the originals destroyed here. */
    private fun handOver(keys: CallKeys): MediaKeys {
        // The copies made so far are wiped if the hand-over fails (GC #21848 item 6).
        val made = mutableListOf<ByteArray>()
        try {
            val send = keys.send().also { made += it }
            val receive = keys.receive().also { made += it }
            // Every call has its four keys (CallKeys.derive): none missing is handed over, fail closed.
            val sendVideo = keys.sendVideo()?.also { made += it }
            val receiveVideo = keys.receiveVideo()?.also { made += it }
            if (sendVideo == null || receiveVideo == null) throw CallSecurityException("no video keys")
            return MediaKeys(keys.suite, send, receive, sendVideo, receiveVideo)
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            made.forEach { it.fill(0) }
            handOverFailedForTest(made)
            throw e
        } finally {
            keys.destroy()
        }
    }

    /** The vault ended [callId]: its key goes, and if no call here has that id while a start is out, it is remembered. */
    private fun forget(callId: String) {
        synchronized(lock) {
            if (!letGo(callId) && starting > 0) {
                endedEarly += callId
                while (endedEarly.size > MAX_KEPT) endedEarly.remove(endedEarly.first())
            }
        }
    }

    /** Lets [callId] go, its key destroyed (rule 3); true if a call here had that id. Under [lock]. */
    private fun keepUpdatable(u: CallUpdates, connectionId: String) {
        updatable[u.callId] = u to connectionId
        while (updatable.size > MAX_KEPT) updatable.remove(updatable.keys.first())
    }

    private fun letGo(callId: String): Boolean {
        updatable.remove(callId)
        val known = placed.remove(callId)?.also { it.destroy() } != null
        return ringing.remove(callId) != null || known
    }

    /**
     * The machine let the call go. Also the backstop for a key that [endedEarly] could not keep track of (more unknown
     * ends than [MAX_KEPT] during one start): the machine still has that end, and lets the call go when it is placed.
     * Nothing is remembered here: the id is one the machine knew, not an end that may overtake a start.
     */
    override fun drop(callId: String) {
        synchronized(lock) { letGo(callId) }
    }

    override suspend fun start(connectionId: String, sdp: String, suites: List<MediaSuite>): PlacedCall =
        start(connectionId, sdp, suites) { true }

    override suspend fun start(connectionId: String, sdp: String, suites: List<MediaSuite>, wanted: () -> Boolean): PlacedCall =
        start(connectionId, sdp, suites, wanted, {})

    override suspend fun start(
        connectionId: String,
        sdp: String,
        suites: List<MediaSuite>,
        wanted: () -> Boolean,
        onCallId: (String) -> Unit,
        notPlaced: (String) -> Unit,
    ): PlacedCall {
        synchronized(lock) { starting++ }
        var held: List<CallEvent.Answer> = emptyList()
        var endedFirst = false
        val call = try {
            // (C2) A device that knows its vault to be C2 starts in form 2 too, naming the connection's key. Without
            // that key no call is placed: form 1 alone would leave a relay by a shared connection undetected.
            placeOnce(connectionId, sdp, suites, wanted, onCallId, notPlaced).also { c ->
                synchronized(lock) {
                    endedFirst = endedEarly.remove(c.callId)
                    if (endedFirst) {
                        // Its end overtook this answer: nothing to keep, and the key goes now (rule 3). The machine
                        // ends the call from the end it already has.
                        c.destroy()
                    } else {
                        placed[c.callId] = c
                        while (placed.size > MAX_KEPT) placed.remove(placed.keys.first())?.destroy()
                    }
                }
            }
        } catch (e: VaultOpException) {
            throw CallRefusedException(e.code, e)
        } catch (e: CallMessageException) {
            throw CallSecurityException("call.start", e)
        } finally {
            synchronized(lock) {
                starting--
                held = heldAnswers.toList()
                if (starting == 0) {
                    heldAnswers.clear()
                    endedEarly.clear()
                }
            }
        }
        // An answer that overtook the vault's answer to `call.start`: checked now, as any answer.
        // Not for a call already ended: it is not kept, and its answer is nobody's (nor held again for another start).
        if (!endedFirst) for (e in held) if (e.callId == call.callId) answer(e)?.let { late.trySend(it) }
        return PlacedCall(call.callId, call.exp, call.ice.servers, call.formTwo)
    }

    /**
     * The `call.start` of one tap. (C2) A form 2 start answered `bad_request` is placed once more, with a new
     * `call_id`, after this device has refreshed both keys it names (VAULT-MESSAGING §10.10 "What each party checks":
     * its own vault's, which `identity.rotate` changes and the device follows as it comes, read again by the start;
     * and the connection's, read again from the vault's list): an identity rotation during the first start. Only
     * once, and only while the call is still [wanted] (a hang-up or a lock meanwhile places nothing more); the second
     * start is in form 2 again, whatever was learnt meanwhile. A second refusal ends the call as the first would have.
     * Each start's `call_id` is told to [onCallId] before it goes, and to [notPlaced] when it is surely no call: nothing
     * of it was sent ([nothingSent]), or the vault refused its one copy with a code that comes before placing
     * ([REFUSED_BEFORE_PLACING]).
     */
    @Suppress("LongParameterList") // start's own, and the hook for an id that is no call
    private suspend fun placeOnce(
        connectionId: String,
        sdp: String,
        suites: List<MediaSuite>,
        wanted: () -> Boolean,
        onCallId: (String) -> Unit,
        notPlaced: (String) -> Unit,
    ): OutgoingCall {
        suspend fun attempt(peerIk: ByteArray?): OutgoingCall {
            var told: String? = null
            return try {
                gateway.start(connectionId, sdp, suites, peerIk, { id -> told = id; onCallId(id) }, wanted)
            } catch (e: VaultOpException) {
                // Only a refusal known to come before the vault places the call, of the one copy sent: any other (an
                // `internal`, an `exists`, an unknown code, or an answer that may be to a re-sent copy) may follow a
                // placed call, so its id keeps its hang-up (a needless one is ignored).
                if (!e.resent && e.code in REFUSED_BEFORE_PLACING) told?.let(notPlaced)
                throw e
            } catch (e: java.io.IOException) {
                if (e.nothingSent) told?.let(notPlaced)
                throw e
            }
        }
        // (C2) A device that knows its vault to be C2 starts in form 2 too, naming the connection's key. Without that
        // key no call is placed: form 1 alone would leave a relay by a shared connection undetected.
        suspend fun key(): ByteArray? = if (formTwo) {
            peerKey(connectionId) ?: throw CallSecurityException("C2 vault without the connection's identity key: no call placed")
        } else {
            null
        }
        val peerIk = key()
        return try {
            attempt(peerIk)
        } catch (e: VaultOpException) {
            val again = if (peerIk != null && e.code == "bad_request") refreshedKey(connectionId, wanted) else null
            attempt(again ?: throw e)
        }
    }

    /**
     * The connection's key for [placeOnce]'s second start, read after the connections are refreshed (at most
     * [REFRESH_MS]); null when the call is no longer [wanted], before or after the refresh. Never null for a key that
     * is gone: then no call is placed at all, and never one in form 1.
     */
    private suspend fun refreshedKey(connectionId: String, wanted: () -> Boolean): ByteArray? {
        if (wanted()) withTimeoutOrNull(REFRESH_MS) { refreshConnections() }
        return if (!wanted()) {
            null
        } else {
            peerKey(connectionId) ?: throw CallSecurityException("the connection's identity key is gone: no call placed")
        }
    }

    override suspend fun answer(callId: String, sdp: String, suites: List<MediaSuite>): MediaKeys {
        val call = synchronized(lock) { ringing.remove(callId) } ?: throw CallSecurityException("no verified offer for this call")
        // The suite was fixed when the offer was checked; an engine that cannot do it must not answer.
        if (call.negotiated.chosen !in suites) throw CallSecurityException("the engine cannot do the negotiated suite")
        return try {
            // An offer in form 2 proves the vault C2 for this call, whatever the `call.list` read has found yet.
            handOver(gateway.answer(call, sdp, keepalive = formTwo || call.formTwo)).also {
                call.updates?.let { u -> synchronized(lock) { keepUpdatable(u, call.connectionId) } }
            }
        } catch (e: CallMessageException) {
            throw CallSecurityException("call.answer", e)
        }
    }

    override suspend fun ringing(callId: String) = gateway.ringing(callId)

    override suspend fun keepalive(callId: String) = gateway.keepalive(callId)

    override suspend fun ice(callId: String, candidates: List<CallCandidate>) = gateway.ice(callId, candidates)

    override suspend fun end(callId: String, reason: String) {
        // This device's own end, for a call it knows: let go, not remembered as an end that overtook a start.
        drop(callId)
        gateway.end(callId, reason)
    }

    private companion object {
        /** One call at a time: anything beyond a few is left over from calls that ended without a word. */
        const val MAX_KEPT = 4

        /** What reading the connections again may take inside the ordered flow of events. */
        const val REFRESH_MS = 3_000L

        /**
         * (VAULT-MESSAGING §10.10) The `call.start` refusals that come before the vault places the call: with one of them
         * to the only copy sent, there is no call to end.
         */
        val REFUSED_BEFORE_PLACING =
            setOf("busy", "not_found", "connection_unavailable", "owner_check_required", "bad_request", "calls_off")
    }
}
