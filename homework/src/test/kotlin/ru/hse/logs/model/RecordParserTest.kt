package ru.hse.logs.model

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RecordParserTest {

    @Test
    fun `parses valid json object with all supported scalar types`() {
        val line = """{"service":"billing","duration":1500,"ratio":0.25,"ok":true,"deleted":false,"message":null}"""
        val record = RecordParser.parseLine(line, sourceName = "app", recordNumber = 1, lineNumber = 10)

        assertEquals(FieldValue.Text("billing"), record["service"])
        assertEquals(FieldValue.Number(1500.0), record["duration"])
        assertEquals(FieldValue.Number(0.25), record["ratio"])
        assertEquals(FieldValue.Logical(true), record["ok"])
        assertEquals(FieldValue.Logical(false), record["deleted"])
        assertEquals(FieldValue.Null, record["message"])

        assertEquals("app", record.metadata.sourceName)
        assertEquals(1L, record.metadata.recordNumber)
        assertEquals(10L, record.metadata.lineNumber)
    }

    @Test
    fun `string values that look like numbers or booleans are not auto-converted`() {
        val line = """{"port":"8080","flag":"true","empty":"null"}"""
        val record = RecordParser.parseLine(line, sourceName = "app", recordNumber = 1, lineNumber = 1)

        assertEquals(FieldValue.Text("8080"), record["port"])
        assertEquals(FieldValue.Text("true"), record["flag"])
        assertEquals(FieldValue.Text("null"), record["empty"])
    }

    @Test
    fun `parses empty json object`() {
        val record = RecordParser.parseLine("{}", sourceName = "app", recordNumber = 1, lineNumber = 1)
        assertEquals(FieldValue.Null, record["anything"])
    }

    @Test
    fun `metadata does not collide with json fields of the same names`() {
        val line = """{"sourceName":"evil","recordNumber":999,"lineNumber":888}"""
        val record = RecordParser.parseLine(line, sourceName = "real-source", recordNumber = 2, lineNumber = 5)

        assertEquals("real-source", record.metadata.sourceName)
        assertEquals(2L, record.metadata.recordNumber)
        assertEquals(5L, record.metadata.lineNumber)

        assertEquals("evil", record.string("sourceName"))
        assertEquals(999.0, record.number("recordNumber"))
        assertEquals(888.0, record.number("lineNumber"))
    }

    @Test
    fun `parses JsonElement directly for http records`() {
        val element = buildJsonObject {
            put("id", 42)
            put("level", "ERROR")
        }
        val record = RecordParser.parseElement(element, sourceName = "http-logs", recordNumber = 7)

        assertEquals(42.0, record.number("id"))
        assertEquals("ERROR", record.string("level"))
        assertNull(record.metadata.lineNumber)
    }

    @Test
    fun `rejects empty and blank lines`() {
        assertFailsWith<RecordParseException> { RecordParser.parseFields("") }
        assertFailsWith<RecordParseException> { RecordParser.parseFields("   \t  ") }
    }

    @Test
    fun `rejects malformed json and trailing tokens`() {
        assertFailsWith<RecordParseException> { RecordParser.parseFields("{broken") }
        assertFailsWith<RecordParseException> { RecordParser.parseFields("""{"a":1}{"b":2}""") }
    }

    @Test
    fun `rejects non-object json roots`() {
        for (input in listOf("[1, 2]", "\"hello\"", "123", "true", "null")) {
            assertFailsWith<RecordParseException>(input) { RecordParser.parseFields(input) }
        }
        assertFailsWith<RecordParseException> { RecordParser.parseFields(JsonPrimitive("not-an-object")) }
    }

    @Test
    fun `rejects nested objects and arrays`() {
        assertFailsWith<RecordParseException> { RecordParser.parseFields("""{"meta":{"a":1}}""") }
        assertFailsWith<RecordParseException> { RecordParser.parseFields("""{"tags":["a","b"]}""") }
    }

    @Test
    fun `rejects overflowing non-finite numbers`() {
        assertFailsWith<RecordParseException> { RecordParser.parseFields("""{"huge":1e500}""") }
    }
}