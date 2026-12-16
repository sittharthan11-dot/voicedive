package com.voicedive.app

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** Tiny protobuf writer: just varints and length-delimited fields. */
class PbWriter {
    private val out = ByteArrayOutputStream()

    private fun raw(v0: Long) {
        var v = v0
        while (true) {
            if (v and 0x7FL.inv() == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
    }

    fun int(field: Int, v: Long): PbWriter {
        raw((field shl 3).toLong())
        raw(v)
        return this
    }

    fun bytes(field: Int, b: ByteArray): PbWriter {
        raw(((field shl 3) or 2).toLong())
        raw(b.size.toLong())
        out.write(b)
        return this
    }

    fun str(field: Int, s: String): PbWriter = bytes(field, s.toByteArray())

    fun msg(field: Int, m: PbWriter): PbWriter = bytes(field, m.toBytes())

    fun toBytes(): ByteArray = out.toByteArray()

    companion object {
        fun varint(v: Long): ByteArray {
            val w = PbWriter()
            w.raw(v)
            return w.toBytes()
        }
    }
}

/** Tiny protobuf reader: field number -> list of values (Long for varints, ByteArray for bytes). */
class PbMsg(private val fields: Map<Int, List<Any>>) {
    fun has(f: Int) = fields.containsKey(f)
    fun int(f: Int): Long = (fields[f]?.firstOrNull() as? Long) ?: 0L
    fun bytes(f: Int): ByteArray? = fields[f]?.firstOrNull() as? ByteArray
    fun msg(f: Int): PbMsg? = bytes(f)?.let { parse(it) }
    fun str(f: Int): String = bytes(f)?.let { String(it) } ?: ""

    companion object {
        fun parse(b: ByteArray): PbMsg {
            val map = HashMap<Int, MutableList<Any>>()
            var i = 0
            fun varint(): Long {
                var shift = 0
                var r = 0L
                while (true) {
                    val x = b[i++].toInt() and 0xFF
                    r = r or ((x and 0x7F).toLong() shl shift)
                    if (x and 0x80 == 0) return r
                    shift += 7
                }
            }
            while (i < b.size) {
                val key = varint()
                val f = (key ushr 3).toInt()
                val v: Any = when ((key and 7).toInt()) {
                    0 -> varint()
                    2 -> {
                        val n = varint().toInt()
                        val s = b.copyOfRange(i, i + n)
                        i += n
                        s
                    }
                    1 -> { i += 8; 0L }
                    5 -> { i += 4; 0L }
                    else -> throw IllegalStateException("Bad protobuf data")
                }
                map.getOrPut(f) { ArrayList() }.add(v)
            }
            return PbMsg(map)
        }
    }
}

/** Messages on the wire are prefixed with their length as a varint. */
object Framing {
    fun write(out: OutputStream, body: ByteArray) {
        out.write(PbWriter.varint(body.size.toLong()))
        out.write(body)
        out.flush()
    }

    fun read(inp: InputStream): ByteArray {
        var shift = 0
        var len = 0L
        while (true) {
            val x = inp.read()
            if (x < 0) throw EOFException("Connection closed")
            len = len or ((x and 0x7F).toLong() shl shift)
            if (x and 0x80 == 0) break
            shift += 7
        }
        val buf = ByteArray(len.toInt())
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("Connection closed")
            off += n
        }
        return buf
    }
}
