package com.jibru.obdserver

import java.util.concurrent.CopyOnWriteArrayList

/** Not Compose state: it's read from the per-client coroutines while the UI edits it. */
object Defaults {
    val defaults: Map<String, MutableList<String>> = mapOf(
        //@formatter:off
        //\r added in rawData
        "ATZ" to replies("ELM327 v1.5\r\r>"),
        "ATI" to replies("ELM327 v1.5\r\r>"),
        "ATRV" to replies("12.6V\r\r>"),
        "ATDP" to replies("AUTO, ISO 15765-4 (CAN 11/500)\r\r>"),
        "ATE0" to replies("OK\r\r>"),
        "ATL0" to replies("OK\r\r>"),
        "ATS0" to replies("OK\r\r>"),
        "ATH0" to replies("OK\r\r>"),
        "ATSP0" to replies("OK\r\r>"),
        "ATST62" to replies("OK\r\r>"),
        
        "0100" to replies("4100BE3FA813\r\r>"),
        "0120" to replies("412080000001\r\r>"),
        "0140" to replies("414000008000\r\r>"),
        "0160" to replies("416000000000\r\r>"),
        "0180" to replies("418000000000\r\r>"),
        "01A0" to replies("41A000000000\r\r>"),
        "01C0" to replies("41C000000000\r\r>"),
        "0104" to replies("4104A0\r\r>"),
        "0105" to replies("410580\r\r>"),
        "0110" to replies("41101AF8\r\r>"),
        "010C" to replies("410C0000\r\r>"),
        "010D" to replies("NO DATA\r\r>"),
        "012F" to replies("412FD0\r\r>"),
        "0146" to replies("414633\r\r>"),
        "0151" to replies("415104\r\r>"),
        "015E" to replies("415E007D\r\r>"),
        "01A6" to replies("41A600036F84\r\r>"),
        "015C" to replies("415C80\r\r>"),
        "0901" to replies("NO DATA\r\r>"),
        "0902" to replies("014\r0: 490201574444\r", "1: 32303733303132\r2:", " 46333532373230\r\r>"),
        //@formatter:on
    )

    private fun replies(vararg replies: String): MutableList<String> = CopyOnWriteArrayList(replies)
}

/** One emulated ELM327 adapter: the [Defaults] reply table is shared, the AT settings are per client. */
class ElmSession {
    private val counters = mutableMapOf<String, Int>()

    var echoOn: Boolean = true; private set
    var spacesOn: Boolean = true; private set
    var headersOn: Boolean = true; private set

    private fun reset() {
        echoOn = true
        spacesOn = true
        headersOn = true
    }

    fun getResponse(request: ByteArray): List<ByteArray> {
        val requestStr = request.decodeToString()
        // ELM327 ignores whitespace and case in commands.
        val command = requestStr.filterNot { it.isWhitespace() }.uppercase()
        when {
            command.startsWith("ATZ") -> reset()
            command.startsWith("ATE") -> command.getOrNull(3)?.digitToIntOrNull()?.let { echoOn = it == 1 }
            command.startsWith("ATS") -> command.getOrNull(3)?.digitToIntOrNull()?.let { spacesOn = it == 1 }
            command.startsWith("ATH") -> command.getOrNull(3)?.digitToIntOrNull()?.let { headersOn = it == 1 }
            else -> Unit
        }
        val counter = counters.getOrPut(command) { 0 } + 1
        counters[command] = counter
        // A real ELM327 accepts any parameter value (ATST64, ATSP6...), clients stall on anything but OK.
        val templates = Defaults.defaults[command] ?: if (command.startsWith("AT")) listOf("OK\r\r>") else null
        val bytes = templates?.mapIndexed { index, bytes -> bytes.encodeToByteArray().updateBasedOnFlags(index, requestStr) }
        return bytes ?: listOf("RE:${request.decodeToString()}\r\r>".encodeToByteArray())
    }

    private fun ByteArray.updateBasedOnFlags(index: Int, requestStr: String): ByteArray {
        var msg = decodeToString()
//        if (!headersOn) {
//            msg = msg.substringAfter("\r")
//        }
        // Spaces before echo: the echoed command would hide the "41" prefix addSpaces looks for.
        if (spacesOn) {
            msg = msg.addSpaces()
        }
        if (echoOn && index == 0) {
            msg = requestStr + msg
        }
        return msg.encodeToByteArray()
    }

    private fun String.addSpaces(): String {
        if (!startsWith("41")) return this
        val hexEnd = indexOf('\r').takeIf { it >= 0 } ?: length
        return substring(0, hexEnd).chunked(2).joinToString(" ", postfix = " ") + substring(hexEnd)
    }
}
