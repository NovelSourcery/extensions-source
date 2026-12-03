package eu.kanade.tachiyomi.novelextension.en.wuxiaworld

import java.io.ByteArrayOutputStream

/** Minimal protobuf reader/writer for the site's gRPC-web API. */
internal class ProtoReader(private val bytes: ByteArray, private var pos: Int, private val end: Int) {
    fun hasMore() = pos < end

    fun varint(): Long {
        var result = 0L
        var shift = 0
        while (pos < end) {
            val b = bytes[pos++].toInt() and 0xff
            result = result or ((b and 0x7f).toLong() shl shift)
            if (b < 0x80) return result
            shift += 7
        }
        return result
    }

    fun tag(): Pair<Int, Int> {
        val t = varint().toInt()
        return (t ushr 3) to (t and 7)
    }

    fun message(): ProtoReader {
        val length = varint().toInt()
        val reader = ProtoReader(bytes, pos, pos + length)
        pos += length
        return reader
    }

    fun string(): String {
        val length = varint().toInt()
        val value = String(bytes, pos, length, Charsets.UTF_8)
        pos += length
        return value
    }

    fun fixed32(): Int {
        val value = (bytes[pos].toInt() and 0xff) or ((bytes[pos + 1].toInt() and 0xff) shl 8) or
            ((bytes[pos + 2].toInt() and 0xff) shl 16) or ((bytes[pos + 3].toInt() and 0xff) shl 24)
        pos += 4
        return value
    }

    fun skip(wireType: Int) {
        when (wireType) {
            0 -> varint()
            1 -> pos += 8
            2 -> {
                val length = varint().toInt()
                pos += length
            }
            5 -> pos += 4
            else -> pos = end
        }
    }

    /** google.protobuf.StringValue */
    fun wrappedString(): String {
        val reader = message()
        var value = ""
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            if (field == 1 && wire == 2) value = reader.string() else reader.skip(wire)
        }
        return value
    }

    /** Decimal sent as units plus nanos. */
    fun decimal(): Double {
        val reader = message()
        var units = 0L
        var nanos = 0
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            when {
                field == 1 && wire == 0 -> units = reader.varint()
                field == 2 && wire == 5 -> nanos = reader.fixed32()
                else -> reader.skip(wire)
            }
        }
        return units + nanos / 1e9
    }
}

internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    private fun varint(value: Long) {
        var v = value
        while (v >= 0x80) {
            out.write(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun bytes(field: Int, value: ByteArray): ProtoWriter {
        varint((field shl 3 or 2).toLong())
        varint(value.size.toLong())
        out.write(value)
        return this
    }

    fun int(field: Int, value: Long): ProtoWriter {
        varint((field shl 3).toLong())
        varint(value)
        return this
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}
