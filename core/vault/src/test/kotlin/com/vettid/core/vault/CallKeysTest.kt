package com.vettid.core.vault

import com.vettid.core.crypto.call.CallMedia
import com.vettid.core.crypto.call.MediaSuite
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** (C4, VAULT-MESSAGING 0.98.0 "Video frames") Each device derives all four direction keys before it wipes `k_call`. */
class CallKeysTest {
    private val n = CallMedia.Negotiated(MediaSuite.AES_128_GCM, listOf(1))
    private val callId = "01JB2Z6V9K3M4N5P6Q7R8S9T50"
    private fun kCall() = ByteArray(32) { (it * 3 + 1).toByte() }

    @Test
    fun fourDistinctKeysEachTheirDirections() {
        val k = kCall()
        val caller = CallKeys.derive(kCall(), n, callId, caller = true)
        val callee = CallKeys.derive(kCall(), n, callId, caller = false)
        val all = listOf(caller.send(), caller.receive(), caller.sendVideo()!!, caller.receiveVideo()!!)
        assertEquals("four distinct keys", 4, all.map { it.toList() }.toSet().size)
        assertArrayEquals(CallMedia.videoDirectionKey(k, n, CallMedia.DIRECTION_CALLER, callId), caller.sendVideo())
        assertArrayEquals(CallMedia.videoDirectionKey(k, n, CallMedia.DIRECTION_CALLEE, callId), caller.receiveVideo())
        // The other side's reverse.
        assertArrayEquals(caller.sendVideo(), callee.receiveVideo())
        assertArrayEquals(caller.receiveVideo(), callee.sendVideo())
        assertArrayEquals(caller.send(), callee.receive())
    }

    @Test
    fun kCallIsWipedAndDestroyTakesTheVideoKeysToo() {
        val k = kCall()
        val keys = CallKeys.derive(k, n, callId, caller = true)
        assertTrue("k_call wiped", k.all { it == 0.toByte() })
        keys.destroy()
        assertThrows(IllegalStateException::class.java) { keys.sendVideo() }
        assertThrows(IllegalStateException::class.java) { keys.receiveVideo() }
    }

    /** (Mutant K04) `destroy` zeroes both video keys, not only audio's. */
    @Test
    @OptIn(MadeByCallApi::class)
    fun destroyZeroesTheVideoKeys() {
        val sendVideo = ByteArray(32) { 7 }
        val receiveVideo = ByteArray(32) { 8 }
        val keys = CallKeys(MediaSuite.AES_128_GCM, ByteArray(32) { 5 }, ByteArray(32) { 6 }, sendVideo, receiveVideo)
        keys.destroy()
        assertTrue(sendVideo.all { it == 0.toByte() })
        assertTrue(receiveVideo.all { it == 0.toByte() })
    }
}
