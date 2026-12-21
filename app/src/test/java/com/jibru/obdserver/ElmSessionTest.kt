package com.jibru.obdserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ElmSessionTest {

    private val session = ElmSession()

    private fun ElmSession.respond(request: String) = getResponse(request.encodeToByteArray()).map { it.decodeToString() }

    private fun respond(request: String) = session.respond(request)

    @Test
    fun `spaces are added when echo is on`() {
        assertEquals(listOf("010C\r41 0C 00 00 \r\r>"), respond("010C\r"))
    }

    @Test
    fun `hex letters keep their order when spaced`() {
        respond("ATE0\r")
        assertEquals(listOf("41 00 BE 3F A8 13 \r\r>"), respond("0100\r"))
    }

    @Test
    fun `no spaces after ATS0`() {
        respond("ATE0\r")
        respond("ATS0\r")
        assertEquals(listOf("4100BE3FA813\r\r>"), respond("0100\r"))
    }

    @Test
    fun `echo is only on the first part of a multi-part response`() {
        val parts = respond("0902\r")
        assertTrue(parts[0].startsWith("0902\r"))
        assertFalse(parts.drop(1).any { it.contains("0902") })
    }

    @Test
    fun `commands match regardless of case and whitespace`() {
        respond("ATE0\r")
        assertEquals(listOf("41 0C 00 00 \r\r>"), respond("01 0c\r\n"))
    }

    @Test
    fun `ATH1 turns headers on`() {
        respond("ATH0\r")
        assertFalse(session.headersOn)
        respond("ATH1\r")
        assertTrue(session.headersOn)
    }

    @Test
    fun `unlisted AT command replies OK`() {
        assertEquals(listOf("ATST64\rOK\r\r>"), respond("ATST64\r"))
    }

    @Test
    fun `info AT commands return data rather than OK`() {
        respond("ATE0\r")
        assertEquals(listOf("ELM327 v1.5\r\r>"), respond("ATI\r"))
        assertEquals(listOf("12.6V\r\r>"), respond("ATRV\r"))
        assertEquals(listOf("AUTO, ISO 15765-4 (CAN 11/500)\r\r>"), respond("ATDP\r"))
    }

    @Test
    fun `unlisted OBD command is still echoed back as RE`() {
        respond("ATE0\r")
        assertEquals(listOf("RE:01FF\r\r\r>"), respond("01FF\r"))
    }

    @Test
    fun `ATZ restores echo`() {
        respond("ATE0\r")
        respond("ATZ\r")
        assertTrue(session.echoOn)
    }

    @Test
    fun `sessions keep their own settings`() {
        val other = ElmSession()
        respond("ATE0\r")
        assertFalse(session.echoOn)
        assertTrue(other.echoOn)
        assertEquals(listOf("010C\r41 0C 00 00 \r\r>"), other.respond("010C\r"))
    }
}
