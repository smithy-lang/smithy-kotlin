/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.fail

class BigDecimalTest {
    @Test
    fun testBigDecimal() {
        val reallyPreciseNumberString = "0.340282366920938463463374607431768211456" // 128 bits of magnitude
        val reallyPreciseNumber = BigDecimal(reallyPreciseNumberString)
        assertEquals(reallyPreciseNumberString, reallyPreciseNumber.toPlainString())
    }

    @Test
    fun testBadBigDecimal() {
        assertFails { BigDecimal("1234567890.1234567890foo") }
    }

    @Test
    fun testMalformedBigDecimalRejected() {
        val tests = listOf(
            "", "+", "-", ".", "e5", "E", "1e", "1e+", "1ee2", "1e5e5", "1.0e5e5", "1.2.3", "1.2.3e-99999",
            "1.x", "--1", "1-2", " 1", "1 ", "0x10", "1." + "x".repeat(1001),
        )
        tests.forEach {
            assertFailsWith<NumberFormatException>("Expected \"${it.take(20)}\" to be rejected") { BigDecimal(it) }
        }
    }

    @Test
    fun testWellFormedBigDecimalAccepted() {
        val tests = mapOf(
            "1." to "1",
            ".5" to "0.5",
            "+1.5" to "1.5",
            "-.5E+1" to "-5",
            "1E2" to "100",
        )
        tests.forEach { (input, expected) ->
            assertEquals(expected, BigDecimal(input).toPlainString(), "Wrong plain string for $input")
        }
    }

    @Test
    fun testEquals() {
        val value = "0.340282366920938463463374607431768211456"
        assertEquals(BigDecimal(value), BigDecimal(value))
    }

    @Test
    fun testExponents() {
        var counter = 0
        data class TestCase(val value: String, val mantissa: BigInteger, val exponent: Int, val id: Int = ++counter)

        val tests = listOf(
            TestCase("0.0", BigInteger("0"), 0),
            TestCase("1.0", BigInteger("1"), 0),
            TestCase("10.0", BigInteger("1"), 1),
            TestCase("11.0", BigInteger("11"), 1),
            TestCase("0.1", BigInteger("1"), -1),
        )

        val failed = tests.flatMap { (value, mantissa, exponent, id) ->
            val bd = BigDecimal(value)
            listOfNotNull(
                runCatching { assertEquals(mantissa, bd.mantissa, "#$id Wrong mantissa") }.exceptionOrNull(),
                runCatching { assertEquals(exponent, bd.exponent, "#$id Wrong exponent") }.exceptionOrNull(),
            )
        }

        if (failed.isNotEmpty()) {
            val msg = failed.joinToString("\n  ", "Failed ${failed.size}/${tests.size} tests:\n  ") { it.message ?: "(null)" }
            throw AssertionError(msg).apply {
                failed.forEach { addSuppressed(it) }
            }
        }
    }

    @Test
    fun testExponent() {
        val mantissa = BigInteger("123456789")
        val exponent = 10
        val value = BigDecimal(mantissa, exponent)
        assertEquals("1.23456789E+10", value.toString())
        assertEquals(mantissa, value.mantissa)
        assertEquals(10, value.exponent)

        assertEquals("12345678900", value.toPlainString())
    }

    @Test
    fun testTrailingZeroesPreservedByMantissaAndExponent() {
        val tests = mapOf(
            ("150" to 0) to "1.50",
            ("-150" to 0) to "-1.50",
            ("5" to -3) to "0.005",
            ("-5" to -3) to "-0.005",
            ("100" to 2) to "100",
        )
        tests.forEach { (input, expected) ->
            val (mantissa, exponent) = input
            assertEquals(expected, BigDecimal(BigInteger(mantissa), exponent).toPlainString(), "Wrong plain string for $input")
        }
    }

    @Test
    fun testTrailingZeroesPreservedByParsing() {
        val tests = mapOf(
            "0.10" to "0.10",
            "-1.50" to "-1.50",
            "0.0100" to "0.0100",
            "0.00" to "0.00",
            "1" to "1",
            "1.00" to "1.00",
            "100" to "100",
            "100.000" to "100.000",
            "1.00E+1" to "10.0",
            "1.50E-2" to "0.0150",
            "1.0E+2" to "100",
        )
        tests.forEach { (input, expected) ->
            assertEquals(expected, BigDecimal(input).toPlainString(), "Wrong plain string for $input")
        }
    }

    @Test
    fun testTrailingZeroesDoNotAffectValue() {
        val value = BigDecimal("32.10")
        assertEquals(BigInteger("321"), value.mantissa)
        assertEquals(1, value.exponent)
        assertEquals(BigDecimal("32.1"), value)
        assertEquals(BigDecimal("32.1").hashCode(), value.hashCode())
        assertEquals(0, value.compareTo(BigDecimal("32.1")))
    }

    @Test
    fun testTrailingZeroesPreservedByArithmetic() {
        // Results take the larger of the operands' scales, as java.math.BigDecimal does
        assertEquals("3.50", (BigDecimal("1.50") + BigDecimal("2")).toPlainString())
        assertEquals("3.50", (BigDecimal("2") + BigDecimal("1.50")).toPlainString())
        assertEquals("1.50", (BigDecimal("0.00") + BigDecimal("1.5")).toPlainString())
        assertEquals("1.50", (BigDecimal("1.5") + BigDecimal("0.00")).toPlainString())
        assertEquals("1.00", (BigDecimal("0.25") + BigDecimal("0.75")).toPlainString())
        assertEquals("0.01", (BigDecimal("1.00") - BigDecimal("0.99")).toPlainString())
        assertEquals("0.50", (BigDecimal("2") - BigDecimal("1.50")).toPlainString())
        assertEquals("-0.50", (BigDecimal("1.50") - BigDecimal("2")).toPlainString())
        assertEquals("0.00", (BigDecimal("1.50") - BigDecimal("1.50")).toPlainString())
        assertEquals("3", (BigDecimal("1") + BigDecimal("2")).toPlainString())
    }
}
