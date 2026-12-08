package com.nemochat.app.llm

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Reensambla UTF-8 que llega troceado por tokens (un emoji/acento puede cortarse entre dos). */
class Utf8StreamDecoder {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = ByteArray(0)

    fun push(bytes: ByteArray): String {
        val all = pending + bytes
        val input = ByteBuffer.wrap(all)
        val out = CharBuffer.allocate(all.size + 4)
        decoder.decode(input, out, false)
        pending = ByteArray(input.remaining()).also { input.get(it) } // bytes incompletos para el siguiente token
        out.flip()
        return out.toString()
    }
}
