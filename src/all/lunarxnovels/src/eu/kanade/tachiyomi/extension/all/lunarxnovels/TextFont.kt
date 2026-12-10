package eu.kanade.tachiyomi.novelextension.all.lunarxnovels

import org.brotli.dec.BrotliInputStream
import java.nio.ByteBuffer

// Volume text is written in private use code points that the viewer's font draws as letters. The font is a
// Geist Mono subset whose glyph slots stay put while the code points assigned to them change, so the cmap
// of each served font maps code points to slots and the slots map to characters.
internal class TextFont(woff2: ByteArray) {
    private val chars: Map<Int, Char>

    init {
        val tables = woff2Tables(woff2)
        val glyphCount = ByteBuffer.wrap(tables.getValue("maxp")).getShort(4).toInt() and 0xFFFF
        if (glyphCount != GLYPH_COUNT) throw Exception("LunarX changed its volume font, open the volume in WebView")
        chars = buildMap {
            cmap(tables.getValue("cmap")).forEach { (code, glyph) ->
                if (code in PRIVATE_USE) SLOT_CHARS[glyph]?.let { put(code, it) }
            }
        }
    }

    fun decode(text: String): String {
        if (text.none { it.code in PRIVATE_USE }) return text
        return buildString(text.length) {
            text.forEach { append(if (it.code in PRIVATE_USE) chars[it.code] ?: it else it) }
        }
    }

    private fun woff2Tables(data: ByteArray): Map<String, ByteArray> {
        val buffer = ByteBuffer.wrap(data)
        if (buffer.getInt(0) != WOFF2_SIGNATURE) throw Exception("Volume font is not WOFF2")
        val tableCount = buffer.getShort(12).toInt() and 0xFFFF
        buffer.position(WOFF2_HEADER_SIZE)
        val entries = List(tableCount) {
            val flags = buffer.get().toInt() and 0xFF
            val tagIndex = flags and 0x3F
            val tag = if (tagIndex == 0x3F) ByteArray(4).also(buffer::get).decodeToString() else KNOWN_TAGS.getOrElse(tagIndex) { "" }
            val origLength = buffer.uIntBase128()
            val transform = flags shr 6
            val transformed = if (tag == "glyf" || tag == "loca") transform == 0 else transform != 0
            tag to if (transformed) buffer.uIntBase128() else origLength
        }
        val stream = BrotliInputStream(data.inputStream(buffer.position(), data.size - buffer.position()))
        return stream.use { input ->
            entries.associate { (tag, length) ->
                tag to ByteArray(length).also { bytes ->
                    var read = 0
                    while (read < length) {
                        val count = input.read(bytes, read, length - read)
                        if (count < 0) throw Exception("Volume font is truncated")
                        read += count
                    }
                }
            }
        }
    }

    private fun ByteBuffer.uIntBase128(): Int {
        var value = 0
        repeat(5) {
            val byte = get().toInt() and 0xFF
            value = (value shl 7) or (byte and 0x7F)
            if (byte and 0x80 == 0) return value
        }
        throw Exception("Bad WOFF2 table length")
    }

    private fun cmap(table: ByteArray): Map<Int, Int> {
        val buffer = ByteBuffer.wrap(table)
        val count = buffer.getShort(2).toInt() and 0xFFFF
        val offsets = List(count) { i ->
            val record = 4 + i * 8
            val platform = buffer.getShort(record).toInt()
            val encoding = buffer.getShort(record + 2).toInt()
            Triple(platform, encoding, buffer.getInt(record + 4))
        }
        val format12 = offsets.firstOrNull { it.first == 3 && it.second == 10 }?.third
        if (format12 != null && buffer.getShort(format12).toInt() == 12) return cmapFormat12(buffer, format12)
        val format4 = offsets.firstOrNull { it.first == 3 && it.second == 1 }?.third
            ?: offsets.firstOrNull { it.first == 0 }?.third
            ?: throw Exception("Volume font has no Unicode cmap")
        return cmapFormat4(buffer, format4)
    }

    private fun cmapFormat12(buffer: ByteBuffer, offset: Int): Map<Int, Int> = buildMap {
        val groups = buffer.getInt(offset + 12)
        repeat(groups) { i ->
            val group = offset + 16 + i * 12
            val start = buffer.getInt(group)
            val end = buffer.getInt(group + 4)
            val glyph = buffer.getInt(group + 8)
            for (code in start..end) put(code, glyph + code - start)
        }
    }

    private fun cmapFormat4(buffer: ByteBuffer, offset: Int): Map<Int, Int> = buildMap {
        val segments = (buffer.getShort(offset + 6).toInt() and 0xFFFF) / 2
        val ends = offset + 14
        val starts = ends + segments * 2 + 2
        val deltas = starts + segments * 2
        val rangeOffsets = deltas + segments * 2
        repeat(segments) { i ->
            val end = buffer.getShort(ends + i * 2).toInt() and 0xFFFF
            val start = buffer.getShort(starts + i * 2).toInt() and 0xFFFF
            val delta = buffer.getShort(deltas + i * 2).toInt()
            val rangeOffsetAt = rangeOffsets + i * 2
            val rangeOffset = buffer.getShort(rangeOffsetAt).toInt() and 0xFFFF
            if (start == 0xFFFF) return@repeat
            for (code in start..end) {
                val glyph = if (rangeOffset == 0) {
                    (code + delta) and 0xFFFF
                } else {
                    val raw = buffer.getShort(rangeOffsetAt + rangeOffset + (code - start) * 2).toInt() and 0xFFFF
                    if (raw == 0) 0 else (raw + delta) and 0xFFFF
                }
                if (glyph != 0) put(code, glyph)
            }
        }
    }

    companion object {
        private const val WOFF2_SIGNATURE = 0x774F4632
        private const val WOFF2_HEADER_SIZE = 48
        private const val GLYPH_COUNT = 557
        private val PRIVATE_USE = 0xE000..0xF8FF

        private val KNOWN_TAGS = listOf(
            "cmap", "head", "hhea", "hmtx", "maxp", "name", "OS/2", "post", "cvt ", "fpgm", "glyf", "loca", "prep",
            "CFF ", "VORG", "EBDT", "EBLC", "gasp", "hdmx", "kern", "LTSH", "PCLT", "VDMX", "vhea", "vmtx", "BASE",
            "GDEF", "GPOS", "GSUB", "EBSC", "JSTF", "MATH", "CBDT", "CBLC", "COLR", "CPAL", "SVG ", "sbix", "acnt",
            "avar", "bdat", "bloc", "bsln", "cvar", "fdsc", "feat", "fmtx", "fvar", "gvar", "hsty", "just", "lcar",
            "mort", "morx", "opbd", "prop", "trak", "Zapf", "Silf", "Glat", "Gloc", "Feat", "Sill",
        )

        // Glyph slot of each character in the served subset, matched against the stock Geist Mono outlines.
        private val SLOT_CHARS: Map<Int, Char> = run {
            val slots = intArrayOf(
                1, 25, 26, 32, 36, 54, 55, 63, 66, 77, 79, 82, 87, 88, 94, 117, 119, 120, 124, 131, 136, 155, 156, 161,
                162, 170, 174, 198, 199, 205, 209, 226, 227, 235, 238, 249, 252, 255, 260, 261, 267, 290, 292, 293,
                297, 304, 309, 328, 329, 334, 335, 343, 350, 351, 352, 353, 354, 355, 356, 357, 358, 359, 395, 396,
                397, 398, 400, 402, 406, 407, 408, 409, 410, 413, 414, 415, 416, 417, 418, 419, 430, 431, 433, 434,
                444, 451, 460, 464, 466, 467, 472, 474, 483, 543,
            )
            val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789.,:;!?*#/\\-_(){}[]\"'@&|$+=><~^%`"
            slots.indices.associate { slots[it] to chars[it] }
        }
    }
}
