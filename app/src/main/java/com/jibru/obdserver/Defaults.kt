package com.jibru.obdserver

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf

object Defaults {
    val defaults = mutableStateMapOf(
        //@formatter:off
        //\r added in rawData
        "ATZ" to mutableStateListOf("ELM327 v1.5\r\r>"),
        "ATI" to mutableStateListOf("ELM327 v1.5\r\r>"),
        "ATRV" to mutableStateListOf("12.6V\r\r>"),
        "ATDP" to mutableStateListOf("AUTO, ISO 15765-4 (CAN 11/500)\r\r>"),
        "ATE0" to mutableStateListOf("OK\r\r>"),
        "ATL0" to mutableStateListOf("OK\r\r>"),
        "ATS0" to mutableStateListOf("OK\r\r>"),
        "ATH0" to mutableStateListOf("OK\r\r>"),
        "ATSP0" to mutableStateListOf("OK\r\r>"),
        "ATST62" to mutableStateListOf("OK\r\r>"),
        
        "0100" to mutableStateListOf("4100BE3FA813\r\r>"),
        "0120" to mutableStateListOf("412080000001\r\r>"),
        "0140" to mutableStateListOf("414000008000\r\r>"),
        "0160" to mutableStateListOf("416000000000\r\r>"),
        "0180" to mutableStateListOf("418000000000\r\r>"),
        "01A0" to mutableStateListOf("41A000000000\r\r>"),
        "01C0" to mutableStateListOf("41C000000000\r\r>"),
        "0104" to mutableStateListOf("4104A0\r\r>"),
        "0105" to mutableStateListOf("410580\r\r>"),
        "0110" to mutableStateListOf("41101AF8\r\r>"),
        "010C" to mutableStateListOf("410C0000\r\r>"),
        "010D" to mutableStateListOf("NO DATA\r\r>"),
        "012F" to mutableStateListOf("412FD0\r\r>"),
        "0146" to mutableStateListOf("414633\r\r>"),
        "0151" to mutableStateListOf("415104\r\r>"),
        "015E" to mutableStateListOf("415E007D\r\r>"),
        "01A6" to mutableStateListOf("41A600036F84\r\r>"),
        "015C" to mutableStateListOf("415C80\r\r>"),
        "0901" to mutableStateListOf("NO DATA\r\r>"),
        "0902" to mutableStateListOf("014\r0: 490201574444\r", "1: 32303733303132\r2:", " 46333532373230\r\r>"),
        //@formatter:on
    )

    val counters = mutableMapOf<String, Int>()

    var echoOn: Boolean = true; private set
    var spacesOn: Boolean = true; private set
    var headersOn: Boolean = true; private set

    /** Restores the ELM327 power-on flags, as a new client expects a freshly reset adapter. */
    fun reset() {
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
        val templates = defaults[command] ?: if (command.startsWith("AT")) listOf("OK\r\r>") else null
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
