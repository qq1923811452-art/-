package com.mistbell.tavern.v3.feature.character

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import java.util.zip.InflaterInputStream

/** Zero-dependency reader for SillyTavern PNG character cards (`chara` / `ccv3` text chunks). */
@Suppress("ReturnCount", "TooManyFunctions")
object PngCharacterCardCodec {
    private const val CHUNK_HEADER_SIZE = 8
    private const val CRC_SIZE = 4
    private const val INTEGER_BYTES = 4
    private const val BITS_PER_BYTE = 8
    private const val BYTE_MASK = 0xFF
    private const val MAX_CHUNK_LENGTH = 64 * 1024 * 1024
    private const val MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024
    private const val INFLATE_BUFFER_BYTES = 8 * 1024
    private const val COMPRESSION_FLAGS_BYTES = 2
    private const val KEY_CCV3 = "ccv3"
    private const val KEY_CHARA = "chara"
    private val CARD_KEYS = setOf(KEY_CCV3, KEY_CHARA)
    private val PNG_SIGNATURE = "\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1)

    fun isPng(bytes: ByteArray): Boolean =
        bytes.size >= PNG_SIGNATURE.size &&
            PNG_SIGNATURE.indices.all { index -> bytes[index] == PNG_SIGNATURE[index] }

    fun extractCardJson(pngBytes: ByteArray): String? {
        if (!isPng(pngBytes)) return null
        val chunks = parseTextChunks(pngBytes)
        val validCcv3 = chunks.firstOrNull { it.first == KEY_CCV3 && isValidJsonObject(it.second) }?.second
        val validChara = chunks.firstOrNull { it.first == KEY_CHARA && isValidJsonObject(it.second) }?.second
        return validCcv3
            ?: validChara
            ?: chunks.firstOrNull { it.first == KEY_CCV3 }?.second
            ?: chunks.firstOrNull { it.first == KEY_CHARA }?.second
    }

    private fun parseTextChunks(pngBytes: ByteArray): List<Pair<String, String>> =
        buildList {
            var offset = PNG_SIGNATURE.size
            while (offset + CHUNK_HEADER_SIZE + CRC_SIZE <= pngBytes.size) {
                val length = readInt(pngBytes, offset)
                val dataStart = offset + CHUNK_HEADER_SIZE
                if (length !in 0..MAX_CHUNK_LENGTH || length > pngBytes.size - dataStart - CRC_SIZE) break
                val dataEnd = dataStart + length
                val type = String(pngBytes, offset + INTEGER_BYTES, INTEGER_BYTES, Charsets.US_ASCII)
                val decoded =
                    when (type) {
                        "tEXt" -> decodeTextChunk(pngBytes, dataStart, dataEnd)
                        "zTXt" -> decodeCompressedTextChunk(pngBytes, dataStart, dataEnd)
                        "iTXt" -> decodeInternationalTextChunk(pngBytes, dataStart, dataEnd)
                        else -> null
                    }
                decoded?.let { add(it) }
                offset = dataEnd + CRC_SIZE
            }
        }

    private fun decodeTextChunk(
        pngBytes: ByteArray,
        start: Int,
        end: Int,
    ): Pair<String, String>? {
        val keywordEnd = indexOfNul(pngBytes, start, end) ?: return null
        val key = keyword(pngBytes, start, keywordEnd)
        if (key !in CARD_KEYS || keywordEnd + 1 > end) return null
        val text = String(pngBytes, keywordEnd + 1, end - keywordEnd - 1, Charsets.ISO_8859_1).trim()
        val json = decodeBase64(text) ?: return null
        return key to json
    }

    private fun decodeCompressedTextChunk(
        pngBytes: ByteArray,
        start: Int,
        end: Int,
    ): Pair<String, String>? {
        val keywordEnd = indexOfNul(pngBytes, start, end) ?: return null
        val key = keyword(pngBytes, start, keywordEnd)
        val methodPos = keywordEnd + 1
        if (key !in CARD_KEYS || methodPos >= end) return null
        if (pngBytes[methodPos].toInt() != 0) return null
        val inflated = inflateBounded(pngBytes, methodPos + 1, end - methodPos - 1) ?: return null
        val text = inflated.toString(Charsets.ISO_8859_1).trim()
        val json = decodeBase64(text) ?: return null
        return key to json
    }

    @Suppress("ReturnCount")
    private fun decodeInternationalTextChunk(
        pngBytes: ByteArray,
        start: Int,
        end: Int,
    ): Pair<String, String>? {
        val keywordEnd = indexOfNul(pngBytes, start, end) ?: return null
        val key = keyword(pngBytes, start, keywordEnd)
        if (key !in CARD_KEYS) return null
        val flagsStart = keywordEnd + 1
        val flagsEnd = flagsStart + COMPRESSION_FLAGS_BYTES
        if (flagsEnd > end) return null
        val compressed = pngBytes[flagsStart].toInt() != 0
        val compressionMethod = pngBytes[flagsStart + 1].toInt()
        if (compressed && compressionMethod != 0) return null
        val languageEnd = indexOfNul(pngBytes, flagsEnd, end) ?: return null
        val translatedEnd = indexOfNul(pngBytes, languageEnd + 1, end) ?: return null
        val textStart = translatedEnd + 1
        if (textStart > end) return null
        val rawTextBytes =
            if (compressed) {
                inflateBounded(pngBytes, textStart, end - textStart) ?: return null
            } else {
                pngBytes.copyOfRange(textStart, end)
            }
        val text = rawTextBytes.toString(Charsets.UTF_8).trim()
        val json = decodeBase64(text) ?: return null
        return key to json
    }

    private fun inflateBounded(
        source: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray? =
        if (length <= 0) {
            null
        } else {
            runCatching {
                InflaterInputStream(ByteArrayInputStream(source, offset, length)).use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(INFLATE_BUFFER_BYTES)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_DECOMPRESSED_BYTES) return null
                        output.write(buffer, 0, read)
                    }
                    output.toByteArray()
                }
            }.getOrNull()
        }

    private fun keyword(
        pngBytes: ByteArray,
        start: Int,
        end: Int,
    ): String = String(pngBytes, start, end - start, Charsets.ISO_8859_1).lowercase(Locale.ROOT)

    private fun decodeBase64(value: String): String? {
        if (value.isBlank()) return null
        val bytes =
            runCatching { Base64.getMimeDecoder().decode(value) }.getOrNull()
                ?: runCatching { Base64.getUrlDecoder().decode(value.filterNot(Char::isWhitespace)) }.getOrNull()
                ?: return null
        return bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").trim().takeIf(String::isNotEmpty)
    }

    private fun isValidJsonObject(candidate: String): Boolean = runCatching { JSONObject(candidate.removePrefix("\uFEFF")) }.isSuccess

    private fun indexOfNul(
        pngBytes: ByteArray,
        start: Int,
        end: Int,
    ): Int? = (start until end).firstOrNull { index -> pngBytes[index].toInt() == 0 }

    private fun readInt(
        bytes: ByteArray,
        offset: Int,
    ): Int {
        var value = 0
        repeat(INTEGER_BYTES) { index ->
            value = (value shl BITS_PER_BYTE) or (bytes[offset + index].toInt() and BYTE_MASK)
        }
        return value
    }
}
