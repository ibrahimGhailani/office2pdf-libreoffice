/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.runtime

/**
 * A deliberately tiny JSON reader for `manifest.json` and LibreOffice's
 * `getVersionInfo()` payload.
 *
 * The library has no JSON dependency (keeps the AAR small and the JVM suite
 * hermetic), and `org.json` is not available in plain JVM unit tests.
 */
internal object MiniJson {
    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWhitespace()
        return value
    }

    fun obj(value: Any?): Map<String, Any?> = value as? Map<String, Any?> ?: emptyMap()

    fun str(map: Map<String, Any?>, key: String): String? = map[key] as? String

    fun long(map: Map<String, Any?>, key: String): Long? = when (val value = map[key]) {
        is Double -> value.toLong()
        is Long -> value
        is String -> value.toLongOrNull()
        else -> null
    }

    fun list(map: Map<String, Any?>, key: String): List<Any?> = map[key] as? List<Any?> ?: emptyList()

    private class Parser(private val text: String) {
        private var index = 0

        fun parseValue(): Any? {
            skipWhitespace()
            if (index >= text.length) return null
            return when (text[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> parseNumber()
            }
        }

        fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }

        private fun parseObject(): Map<String, Any?> {
            val result = LinkedHashMap<String, Any?>()
            index++ // {
            skipWhitespace()
            if (index < text.length && text[index] == '}') {
                index++
                return result
            }
            while (index < text.length) {
                skipWhitespace()
                if (index >= text.length || text[index] != '"') return result
                val key = parseString()
                skipWhitespace()
                if (index < text.length && text[index] == ':') index++
                result[key] = parseValue()
                skipWhitespace()
                if (index < text.length && text[index] == ',') {
                    index++
                    continue
                }
                if (index < text.length && text[index] == '}') index++
                return result
            }
            return result
        }

        private fun parseArray(): List<Any?> {
            val result = ArrayList<Any?>()
            index++ // [
            skipWhitespace()
            if (index < text.length && text[index] == ']') {
                index++
                return result
            }
            while (index < text.length) {
                result += parseValue()
                skipWhitespace()
                if (index < text.length && text[index] == ',') {
                    index++
                    continue
                }
                if (index < text.length && text[index] == ']') index++
                return result
            }
            return result
        }

        private fun parseString(): String {
            index++ // opening quote
            val builder = StringBuilder()
            while (index < text.length) {
                val ch = text[index++]
                when (ch) {
                    '"' -> return builder.toString()
                    '\\' -> {
                        if (index >= text.length) return builder.toString()
                        when (val escaped = text[index++]) {
                            '"' -> builder.append('"')
                            '\\' -> builder.append('\\')
                            '/' -> builder.append('/')
                            'b' -> builder.append('\b')
                            'f' -> builder.append('\u000C')
                            'n' -> builder.append('\n')
                            'r' -> builder.append('\r')
                            't' -> builder.append('\t')
                            'u' -> {
                                if (index + 4 <= text.length) {
                                    val hex = text.substring(index, index + 4)
                                    index += 4
                                    hex.toIntOrNull(16)?.let { builder.append(it.toChar()) }
                                }
                            }
                            else -> builder.append(escaped)
                        }
                    }
                    else -> builder.append(ch)
                }
            }
            return builder.toString()
        }

        private fun parseNumber(): Any? {
            val start = index
            while (index < text.length && (text[index].isDigit() || text[index] in "-+.eE")) index++
            val slice = text.substring(start, index)
            return slice.toDoubleOrNull()
        }

        private fun literal(token: String, value: Any?): Any? {
            if (text.startsWith(token, index)) {
                index += token.length
                return value
            }
            index++
            return null
        }
    }
}
