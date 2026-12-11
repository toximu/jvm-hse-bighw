package ru.hse.logs.model

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class LogRecordTest {

    private fun sampleRecord(): LogRecord = LogRecord(
        fields = mapOf(
            "service" to FieldValue.Text("billing"),
            "duration" to FieldValue.Number(1500.0),
            "retryable" to FieldValue.Logical(true),
            "message" to FieldValue.Null,
        ),
        metadata = RecordMetadata(sourceName = "app", recordNumber = 1, lineNumber = 1),
    )

    @Test
    fun `index operator returns FieldValue or Null when missing`() {
        val r: RecordAccess = sampleRecord()
        assertEquals(FieldValue.Text("billing"), r["service"])
        assertEquals(FieldValue.Number(1500.0), r["duration"])
        assertEquals(FieldValue.Logical(true), r["retryable"])
        assertEquals(FieldValue.Null, r["message"])
        assertEquals(FieldValue.Null, r["missing"])
    }

    @Test
    fun `typed getters return values for matching non-null fields`() {
        val r: RecordAccess = sampleRecord()
        assertEquals("billing", r.string("service"))
        assertEquals(1500.0, r.number("duration"))
        assertEquals(true, r.boolean("retryable"))
    }

    @Test
    fun `orNull getters return null for json null and missing fields`() {
        val r: RecordAccess = sampleRecord()
        assertNull(r.stringOrNull("message"))
        assertNull(r.numberOrNull("message"))
        assertNull(r.booleanOrNull("message"))

        assertNull(r.stringOrNull("missing"))
        assertNull(r.numberOrNull("missing"))
        assertNull(r.booleanOrNull("missing"))
    }

    @Test
    fun `non-null getters fail on json null or missing fields with diagnostic details`() {
        val r: RecordAccess = sampleRecord()

        val nullErr = assertFailsWith<FieldAccessException> { r.string("message") }
        assertEquals("message", nullErr.fieldName)
        assertEquals("String", nullErr.expectedType)
        assertContains(nullErr.message!!, "message")
        assertContains(nullErr.message!!, "String")

        val missingErr = assertFailsWith<FieldAccessException> { r.number("unknown") }
        assertEquals("unknown", missingErr.fieldName)
        assertEquals("Number", missingErr.expectedType)
        assertContains(missingErr.message!!, "unknown")
        assertContains(missingErr.message!!, "Number")

        assertFailsWith<FieldAccessException> { r.boolean("unknown") }
    }

    @Test
    fun `both strict and orNull getters fail on type mismatch`() {
        val r: RecordAccess = sampleRecord()

        val e1 = assertFailsWith<FieldAccessException> { r.number("service") }
        assertEquals("service", e1.fieldName)
        assertEquals("Number", e1.expectedType)
        assertEquals("String", e1.actualType)

        val e2 = assertFailsWith<FieldAccessException> { r.numberOrNull("service") }
        assertEquals("service", e2.fieldName)
        assertEquals("Number", e2.expectedType)
        assertEquals("String", e2.actualType)

        assertFailsWith<FieldAccessException> { r.stringOrNull("duration") }
        assertFailsWith<FieldAccessException> { r.booleanOrNull("duration") }
        assertFailsWith<FieldAccessException> { r.string("retryable") }
    }

    @Test
    fun `field values format properly for print`() {
        assertEquals("billing", FieldValue.Text("billing").toDisplayString())
        assertEquals("1500.0", FieldValue.Number(1500.0).toDisplayString())
        assertEquals("true", FieldValue.Logical(true).toDisplayString())
        assertEquals("null", FieldValue.Null.toDisplayString())
    }

    @Test
    fun `record makes defensive copy of initial map`() {
        val mutable = mutableMapOf<String, FieldValue>("a" to FieldValue.Text("initial"))
        val record = LogRecord(mutable, RecordMetadata("src", 1))
        mutable["a"] = FieldValue.Text("mutated")
        mutable["b"] = FieldValue.Number(42.0)

        assertEquals("initial", record.string("a"))
        assertEquals(FieldValue.Null, record["b"])
    }
}