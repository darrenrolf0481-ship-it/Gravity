package com.example.agent

import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import okio.Buffer

internal class JsonParseException(message: String) : Exception(message)

/**
 * Pure-JVM JSON codec backed by Moshi's streaming JsonReader/JsonWriter (already bundled).
 * Preserves integral numbers as Long so strict schema integer validation is exact on JVM and Android.
 */
internal object AgentJson {
    fun parseObject(text: String): Map<String, Any?> {
        val reader = JsonReader.of(Buffer().writeUtf8(text))
        reader.isLenient = false
        try {
            if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                throw JsonParseException("Expected JSON object.")
            }
            val obj = readObject(reader)
            if (reader.peek() != JsonReader.Token.END_DOCUMENT) {
                throw JsonParseException("Unexpected trailing JSON tokens.")
            }
            return obj
        } catch (e: JsonParseException) {
            throw e
        } catch (e: Exception) {
            throw JsonParseException(e.message ?: "Invalid JSON.")
        }
    }

    fun encode(value: Any?, pretty: Boolean = false): String {
        val buf = Buffer()
        val writer = JsonWriter.of(buf)
        writer.serializeNulls = true
        if (pretty) writer.indent = "  "
        writeValue(writer, value)
        writer.flush()
        return buf.readUtf8()
    }

    private fun readValue(reader: JsonReader): Any? = when (reader.peek()) {
        JsonReader.Token.BEGIN_OBJECT -> readObject(reader)
        JsonReader.Token.BEGIN_ARRAY -> readArray(reader)
        JsonReader.Token.STRING -> reader.nextString()
        JsonReader.Token.BOOLEAN -> reader.nextBoolean()
        JsonReader.Token.NULL -> reader.nextNull<Any?>()
        JsonReader.Token.NUMBER -> {
            val raw = reader.nextString()
            raw.toLongOrNull() ?: raw.toDoubleOrNull()
                ?: throw JsonDataException("Invalid number: $raw")
        }
        else -> throw JsonParseException("Unexpected token: ${reader.peek()}")
    }

    private fun readObject(reader: JsonReader): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>()
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            map[key] = readValue(reader)
        }
        reader.endObject()
        return map
    }

    private fun readArray(reader: JsonReader): List<Any?> {
        val list = mutableListOf<Any?>()
        reader.beginArray()
        while (reader.hasNext()) {
            list.add(readValue(reader))
        }
        reader.endArray()
        return list
    }

    private fun writeValue(writer: JsonWriter, value: Any?) {
        when (value) {
            null -> writer.nullValue()
            is Boolean -> writer.value(value)
            is Int -> writer.value(value.toLong())
            is Long -> writer.value(value)
            is Double -> writer.value(value)
            is Float -> writer.value(value.toDouble())
            is Number -> writer.value(value)
            is String -> writer.value(value)
            is Map<*, *> -> {
                writer.beginObject()
                value.forEach { (k, v) ->
                    writer.name(k.toString())
                    writeValue(writer, v)
                }
                writer.endObject()
            }
            is Iterable<*> -> {
                writer.beginArray()
                value.forEach { writeValue(writer, it) }
                writer.endArray()
            }
            else -> writer.value(value.toString())
        }
    }
}
