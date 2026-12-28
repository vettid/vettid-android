// Test data: the wire bodies are clearer on one line.
@file:Suppress("MaxLineLength")

package com.vettid.core.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The wire shapes of VAULT-MESSAGING 0.101.4 §10.5 (`outcome`, the whole conversation's delete) and §10.9 (`connection_name`). */
class MessageOutcomeApiTest {
    private fun message(more: String) = VaultJson.decode(
        Message.serializer(),
        VaultJson.parseObject(
            """{"connection_id":"c1","message_id":"m1","direction":"out","text":"hi","sent_at":"2026-12-27T12:00:00Z"$more}""".toByteArray(),
        ),
    )

    @Test
    fun aConversationsDeleteNamesTheConnectionAndThroughAlone() {
        assertEquals("""{"connection_id":"c1","through":"m9"}""", conversationDeleteBody("c1", "m9").toString())
    }

    @Test
    fun theOutcomeIsReadAsSentAndMayBeAbsent() {
        assertNull(message("").outcome)
        assertEquals("not_confirmed", message(""","outcome":"not_confirmed"""").outcome)
        assertEquals("later", message(""","outcome":"later"""").outcome)
    }

    @Test
    fun aFeedItemCarriesTheConnectionsName() {
        val i = VaultJson.decode(
            FeedItem.serializer(),
            VaultJson.parseObject(
                (
                    """{"item_id":"i","seq":1,"kind":"message.not_delivered","at":"2026-12-27T12:00:00Z","status":"active",""" +
                        """"priority":"normal","connection_id":"c1","connection_name":"Sam Lee","ref":"x","count":3}"""
                    ).toByteArray(),
            ),
        )
        assertEquals("Sam Lee", i.connectionName)
        assertEquals(3, i.count)
    }
}
