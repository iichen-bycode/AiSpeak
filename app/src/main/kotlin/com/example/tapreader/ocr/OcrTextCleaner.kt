package com.example.tapreader.ocr

object OcrTextCleaner {
    private val timestamp = Regex("(?<!\\d)(?:[01]?\\d|2[0-3]):[0-5]\\d(?!\\d)")
    private val nonTextNoise = Regex("[^\\p{L}\\p{N}\\p{IsHan}\\s，。！？；：、,.!?;:'\"“”‘’()（）《》【】\\-—…]")
    private val whitespace = Regex("[\\t\\x0B\\f\\r ]+")
    private val repeatedBlankLines = Regex("\\n{3,}")
    private val onlyNoise = Regex("^[\\p{P}\\p{S}\\s]+$")
    private val placeholders = setOf("图片", "语音", "表情", "加载中", "点击重试", "null")

    fun clean(raw: String): String {
        val noTimes = timestamp.replace(raw, " ")
        val noEmojiAndNoise = nonTextNoise.replace(noTimes, "")
        val lines = noEmojiAndNoise
            .lineSequence()
            .map { whitespace.replace(it, " ").trim() }
            .filter { it.isNotBlank() && !onlyNoise.matches(it) }
            .filterNot { it in placeholders }
            .distinct()
            .toList()
        return repeatedBlankLines.replace(lines.joinToString("\n"), "\n\n").trim()
    }
}
