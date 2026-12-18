/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.hashing.pure

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * dudect-style timing leak tests (Reparaz, Balasch, Verbauwhede, "Dude, is my code constant time?", 2017). Each test
 * times one operation on two classes of secret input, usually a fixed value and fresh random values, interleaved in
 * random order. Welch's t-test then compares the two timing distributions, both whole and cropped at several
 * percentiles to drop noisy outliers. |t| above [T_THRESHOLD] in any crop means the classes are distinguishable, i.e. a
 * timing leak.
 *
 * Testing 6 crops per run raises the chance of a false alarm, so a run over the threshold is repeated with fresh
 * inputs and only fails if the repeat is over it too. Operations near the timer's resolution are timed in batches.
 *
 * Some Intel CPUs run mostly-zero values slightly faster even through constant-time code, because of data-dependent
 * optimizations in the CPU itself (see DudectTimingTest.md next to this file). Tests whose fixed input is sparse pass
 * `sparse = true`. A probe, run before the first test that needs it, times a chain of squarings on 1 against the same
 * chain on a dense value. Where the probe shows a gap on an x86-64 Intel CPU, a sparse test fails only if some crop
 * has both |t| over the threshold and a mean-time gap over [GAP_FLOOR]. Every other test, and every test on other
 * hosts, uses the |t| rule alone.
 *
 * Slow and machine-sensitive, so excluded from normal test runs. Run with `-Pdudect` (see runtime-core's build file).
 */
class DudectTimingTest {
    @Test
    fun testBaseMultiplyIsConstantTime() = assertNoLeak("k * G, k = 1 vs random", 100_000, ONE, { randomBelow(it, N) }) {
        sink += baseMultiplyAffineX(it)[0]
    }

    @Test
    fun testBaseMultiplySparseScalarIsConstantTime() {
        // Only the top nibble set: 63 zero nibbles, at the far end of the table from k = 1
        val sparse = IntArray(8).apply { this[7] = 0x10000000 }
        assertNoLeak("k * G, k = 2^252 vs random", 100_000, sparse, { randomBelow(it, N) }, sparse = true) {
            sink += baseMultiplyAffineX(it)[0]
        }
    }

    @Test
    fun testBaseMultiplyMaxScalarIsConstantTime() = assertNoLeak("k * G, k = n - 1 vs random", 100_000, N_MINUS_ONE, { randomBelow(it, N) }) {
        sink += baseMultiplyAffineX(it)[0]
    }

    @Test
    fun testBaseMultiplyDenseScalarIsConstantTime() = assertNoLeak("k * G, dense k vs random", 100_000, DENSE_A, { randomBelow(it, N) }) {
        sink += baseMultiplyAffineX(it)[0]
    }

    @Test
    fun testScalarInverseIsConstantTime() = assertNoLeak("safegcd mod n, 1 vs random", 200_000, ONE, { randomBelow(it, N) }) {
        sink += invertModN(it)[0]
    }

    @Test
    fun testScalarInverseMaxIsConstantTime() = assertNoLeak("safegcd mod n, n - 1 vs random", 200_000, N_MINUS_ONE, { randomBelow(it, N) }) {
        sink += invertModN(it)[0]
    }

    @Test
    fun testFieldInverseIsConstantTime() = assertNoLeak("invert mod p, 1 vs random", 100_000, ONE, { randomBelow(it, P) }, sparse = true) {
        sink += SolinasP256Field.invert(it)[0]
    }

    @Test
    fun testFieldInverseDenseIsConstantTime() = assertNoLeak("invert mod p, dense vs random", 100_000, DENSE_A, { randomBelow(it, P) }) {
        sink += SolinasP256Field.invert(it)[0]
    }

    @Test
    fun testFieldMultiplyIsConstantTime() {
        // 0 * 0 makes every Solinas reduction term zero
        val zero = IntArray(8)
        assertNoLeak("multiply mod p, 0 vs random", 100_000, zero, { randomBelow(it, P) }, batch = FIELD_BATCH, sparse = true) {
            sink += SolinasP256Field.multiply(it, it)[0]
        }
    }

    @Test
    fun testFieldMultiplyMaxCarryIsConstantTime() {
        // (p - 1)^2 makes every product word and every reduction term as large as it gets, so the carries and the
        // folds of `top` in reduce are at their extreme
        assertNoLeak("multiply mod p, p - 1 vs random", 100_000, P_MINUS_ONE, { randomBelow(it, P) }, batch = FIELD_BATCH) {
            sink += SolinasP256Field.multiply(it, it)[0]
        }
    }

    @Test
    fun testScalarMultiplyIsConstantTime() {
        // The nonce-dependent mod-n steps of signing (k^-1 times (h + r * d)) are Montgomery multiplies
        assertNoLeak("multiply mod n, n - 1 vs random", 100_000, N_MINUS_ONE, { randomBelow(it, N) }, batch = FIELD_BATCH) {
            sink += p256ScalarField.multiply(it, it)[0]
        }
    }

    // Every signing sample, in both classes, signs a fresh random message, so the nonce varies in both classes and only
    // the key tells them apart. Neither class gets a fresh key every sample: on some CPUs (seen on AMD Zen 4) signing
    // with the same key every sample is faster than with a fresh key each time, whatever the key's value. So the other
    // class either reuses keys from a small pool or uses one fixed key of its own.

    @Test
    fun testSignIsConstantTime() {
        val pool = List(SIGN_KEY_POOL_SIZE) { randomBelow(Random(SEED + 2 + it), N).toKeyBytes() }
        assertSignNoLeak("sign, key = 1 vs a pool of $SIGN_KEY_POOL_SIZE random keys, random messages", ONE.toKeyBytes()) {
            pool[it.nextInt(pool.size)]
        }
    }

    @Test
    fun testSignDenseKeyIsConstantTime() {
        val other = DENSE_B.toKeyBytes()
        assertSignNoLeak("sign, dense key A vs dense key B, random messages", DENSE_A.toKeyBytes()) { other }
    }

    /**
     * Fails if the host was set up to time data-independently (DUDECT_DOIT=enabled, see .github/scripts/dudect-doit.sh)
     * but the probe still sees mostly-zero values run at a different speed
     */
    @Test
    fun testDoitModeRemovesProbeGap() {
        val probe = DudectHost.probe
        assertFalse(
            DudectHost.doit == "enabled" && probe.dataDependent,
            "DUDECT_DOIT=enabled, but the probe still shows data-dependent timing: max |t| = " +
                "${probe.first.maxAbsT} then ${probe.repeat?.maxAbsT}",
        )
    }

    /**
     * The probe's gap loosens the sparse tests, so it must itself stay under [GAP_FLOOR]. A larger gap points to a leak
     * in the squaring code rather than in the CPU.
     */
    @Test
    fun testProbeGapIsBelowFloor() {
        val probe = DudectHost.probe
        assertFalse(
            probe.aboveFloor,
            "probe gap over the floor: max significant gap ${probe.first.maxSignificantGap} then " +
                "${probe.repeat?.maxSignificantGap}",
        )
    }

    /** Positive control: variable-time double-and-add k * G must be caught, or the harness can't see leaks */
    @Test
    fun testReferenceBaseMultiplyLeaks() {
        val result = measure(20_000, Random(SEED), { ONE.copyOf() }, { randomBelow(it, N) }, 1) {
            sink += referenceBaseMultiplyAffineX(it)[0]
        }
        assertControlCaught("CONTROL double-and-add k * G, k = 1 vs random", result)
    }

    /**
     * Positive control for the batched configuration the field tests use: an early-exit zero check, a few nanoseconds
     * slower on the all-zero fixed input, must still be caught when timed [FIELD_BATCH] at a time
     */
    @Test
    fun testBatchedEarlyExitLeaks() {
        val zero = IntArray(8)
        val result = measure(100_000, Random(SEED), { zero.copyOf() }, { randomBelow(it, P) }, FIELD_BATCH) {
            var i = 7
            while (i >= 0 && it[i] == 0) i--
            sink += i
        }
        assertControlCaught("CONTROL batched early-exit zero check, 0 vs random", result)
    }

    private class SignInput(val key: ByteArray, val message: ByteArray)

    /** [otherKey] picks the other class's key for each sample */
    private fun assertSignNoLeak(label: String, fixedKey: ByteArray, otherKey: (Random) -> ByteArray) {
        assertNoLeak(
            label,
            100_000,
            fixed = { random: Random -> SignInput(fixedKey.copyOf(), random.nextBytes(64)) },
            other = { random -> SignInput(otherKey(random).copyOf(), random.nextBytes(64)) },
        ) {
            sink += pureEcdsaSecp256r1(it.key, it.message)[5]
        }
    }

    /** A control must be caught by the |t| rule and, where sparse tests use the floor, by the floor too */
    private fun assertControlCaught(label: String, result: Result) {
        val gate = sparseGate()
        report(label, result, gate)
        assertTrue(result.maxAbsT > T_THRESHOLD, "$label: expected a leak, got max |t| = ${result.maxAbsT}")
        if (gate == Gate.FLOOR) {
            assertTrue(result.leaks(Gate.FLOOR), "$label: expected a gap over the floor, got ${result.maxSignificantGap}")
        }
    }

    private fun assertNoLeak(
        label: String,
        samples: Int,
        fixed: IntArray,
        other: (Random) -> IntArray,
        batch: Int = 1,
        sparse: Boolean = false,
        op: (IntArray) -> Unit,
    ) = assertNoLeak(label, samples, { fixed.copyOf() }, other, batch, sparse, op)

    /**
     * [fixed] is called for every fixed-class sample, so each gets its own input object and the fixed class isn't
     * favored by always hitting one cache line
     */
    private fun <T> assertNoLeak(
        label: String,
        samples: Int,
        fixed: (Random) -> T,
        other: (Random) -> T,
        batch: Int = 1,
        sparse: Boolean = false,
        op: (T) -> Unit,
    ) {
        val gate = if (sparse) sparseGate() else Gate.STRICT
        val first = measure(samples, Random(SEED), fixed, other, batch, op)
        report(label, first, gate)
        if (!first.leaks(gate)) return

        val repeat = measure(samples, Random(SEED + 1), fixed, other, batch, op)
        report("$label (repeat)", repeat, gate)
        assertFalse(
            repeat.leaks(gate),
            "$label: timing leak, max |t| = ${first.maxAbsT} then ${repeat.maxAbsT}, " +
                "max significant gap ${first.maxSignificantGap} then ${repeat.maxSignificantGap}",
        )
    }
}

/** How a test decides a leak: by |t| alone, or by |t| and a mean-time gap over [GAP_FLOOR] in the same crop */
private enum class Gate { STRICT, FLOOR }

/** The floor applies only where the probe shows data-dependent timing and the CPU is one known to cause it */
private fun sparseGate(): Gate = if (DudectHost.probe.dataDependent && DudectHost.intelX86) Gate.FLOOR else Gate.STRICT

private fun Result.leaks(gate: Gate): Boolean = when (gate) {
    Gate.STRICT -> maxAbsT >= T_THRESHOLD
    Gate.FLOOR -> crops.any { abs(it.t) >= T_THRESHOLD && abs(it.gap) > GAP_FLOOR }
}

/**
 * The probe: 32 chained squarings mod p on 1 vs the same on a dense value. Both inputs are fixed, so only their values
 * differ. Constant-time code times both alike unless the CPU itself speeds up mostly-zero values.
 */
private class Probe(val first: Result, val repeat: Result?) {
    /** Both runs over the |t| threshold */
    val dataDependent: Boolean get() = repeat != null && repeat.maxAbsT >= T_THRESHOLD

    /** Both runs over the |t| threshold with a gap over [GAP_FLOOR] in the same crop */
    val aboveFloor: Boolean get() = repeat != null && first.leaks(Gate.FLOOR) && repeat.leaks(Gate.FLOOR)
}

/** This host's timing setup, measured once per test process and printed as a DUDECT header line */
private object DudectHost {
    /** Set by .github/scripts/dudect-doit.sh: enabled, restored, unsupported or unavailable */
    val doit: String = dudectEnvironmentVariable("DUDECT_DOIT") ?: "unset"

    val intelX86: Boolean = dudectCpuIsIntelX86()

    val probe: Probe by lazy {
        val run = { seed: Int ->
            measure(PROBE_SAMPLES, Random(seed), { ONE.copyOf() }, { DENSE_A.copyOf() }, 1) {
                sink += SolinasP256Field.squareTimes(it, 32)[0]
            }
        }
        val first = run(SEED)
        val repeat = if (first.maxAbsT >= T_THRESHOLD) run(SEED + 1) else null
        Probe(first, repeat).also {
            val t = first.maxAbsT.format() + (repeat?.let { r -> " then ${r.maxAbsT.format()}" } ?: "")
            val gate = if (it.dataDependent && intelX86) Gate.FLOOR else Gate.STRICT
            println(
                "DUDECT | host | DUDECT_DOIT=$doit | intel-x86=$intelX86 | timer $DUDECT_TIMER_UNIT | " +
                    "probe 32 squarings 1 vs dense max |t| $t | sparse tests ${gate.name.lowercase()}",
            )
        }
    }
}

/**
 * One crop's Welch t and gap. The gap is (fixed-class mean - other-class mean) / other-class mean.
 */
private class Crop(val name: String, val t: Double, val gap: Double)

/** [medianGap] is the gap between the two classes' medians */
private class Result(val crops: List<Crop>, val medianGap: Double, val medianTicks: Long) {
    val maxAbsT: Double get() = crops.maxOf { abs(it.t) }

    /** The gap in the crop with the largest |t| */
    val gapAtMaxT: Double get() = crops.maxBy { abs(it.t) }.gap

    /** The largest |gap| among crops over the |t| threshold, or 0 if there are none */
    val maxSignificantGap: Double get() = crops.filter { abs(it.t) >= T_THRESHOLD }.maxOfOrNull { abs(it.gap) } ?: 0.0
}

private fun report(label: String, result: Result, gate: Gate) {
    val ts = result.crops.joinToString(" ") { "${it.name}=${it.t.format()}" }
    val gap = "gap ${(result.gapAtMaxT * 100).format(4)}% max-significant-gap ${(result.maxSignificantGap * 100).format(4)}% " +
        "median-gap ${(result.medianGap * 100).format(4)}%"
    println(
        "DUDECT | $label | median ${result.medianTicks} $DUDECT_TIMER_UNIT | max |t| ${result.maxAbsT.format()} | $gap | " +
            "${gate.name.lowercase()} | $ts",
    )
}

/** Sink for results, so the optimizer can't drop the timed operations */
private var sink = 0

/** Times [batch] back-to-back calls of [op] per sample, each on a different input of that sample's class */
private fun <T> measure(samples: Int, random: Random, fixedInput: (Random) -> T, otherInput: (Random) -> T, batch: Int, op: (T) -> Unit): Result {
    // Inputs are generated up front so their cost isn't timed
    val classes = BooleanArray(samples) { random.nextBoolean() }
    val inputs = List(samples) { i -> List(batch) { if (classes[i]) fixedInput(random) else otherInput(random) } }

    // Warm up (JIT) on both classes
    repeat(minOf(samples, 5_000)) { i -> inputs[i].forEach(op) }

    val times = LongArray(samples)
    for (i in 0 until samples) {
        val batchInputs = inputs[i]
        val start = dudectTimerStart()
        for (j in 0 until batch) op(batchInputs[j])
        times[i] = dudectTimerEnd() - start
    }

    // As in dudect: test the whole set plus sets cropped at percentiles of the pooled timings
    val sorted = times.sorted()
    val cutoffs = listOf("all" to Long.MAX_VALUE) +
        listOf(50, 75, 90, 95, 99).map { pct -> "p$pct" to sorted[sorted.size * pct / 100] }
    val crops = cutoffs.mapNotNull { (name, cutoff) ->
        val fixedStats = Welford()
        val otherStats = Welford()
        for (i in 0 until samples) {
            if (times[i] > cutoff) continue
            if (classes[i]) fixedStats.add(times[i].toDouble()) else otherStats.add(times[i].toDouble())
        }
        // A crop that leaves too few samples in either class can't estimate a variance
        if (fixedStats.count < MIN_CLASS_SAMPLES || otherStats.count < MIN_CLASS_SAMPLES) {
            null
        } else {
            Crop(name, welchT(fixedStats, otherStats), relativeGap(fixedStats.mean, otherStats.mean))
        }
    }
    check(crops.isNotEmpty()) { "too few samples per class" }
    val fixedMedian = times.filterIndexed { i, _ -> classes[i] }.sorted().let { it[it.size / 2] }.toDouble()
    val otherMedian = times.filterIndexed { i, _ -> !classes[i] }.sorted().let { it[it.size / 2] }.toDouble()
    return Result(crops, relativeGap(fixedMedian, otherMedian), sorted[sorted.size / 2] / batch)
}

/** (a - b) / b. A coarse counter can read 0 for a whole crop, so b = 0 gives 0 if a is too and infinity otherwise. */
private fun relativeGap(a: Double, b: Double): Double = when {
    b != 0.0 -> (a - b) / b
    a == 0.0 -> 0.0
    else -> Double.POSITIVE_INFINITY
}

/** Running mean and variance */
private class Welford {
    var count = 0
    var mean = 0.0
    var m2 = 0.0

    fun add(x: Double) {
        count++
        val delta = x - mean
        mean += delta / count
        m2 += delta * (x - mean)
    }

    val variance: Double get() = if (count > 1) m2 / (count - 1) else 0.0
}

/** Welch's t. With no variance in either class, any difference in means is a certain leak. */
private fun welchT(a: Welford, b: Welford): Double {
    val se = sqrt(a.variance / a.count + b.variance / b.count)
    return when {
        se > 0.0 -> (a.mean - b.mean) / se
        a.mean == b.mean -> 0.0
        else -> Double.POSITIVE_INFINITY
    }
}

private fun Double.format(decimals: Int = 2): String {
    var scale = 1.0
    repeat(decimals) { scale *= 10 }
    return (kotlin.math.round(this * scale) / scale).toString()
}

private fun IntArray.toKeyBytes(): ByteArray = ByteArray(32).also { out ->
    for (i in 0 until 8) out.putIntBe(28 - 4 * i, this[i])
}

/** Uniform nonzero value below [modulus] */
private fun randomBelow(random: Random, modulus: IntArray): IntArray {
    while (true) {
        val candidate = IntArray(8) { random.nextInt() }
        if (candidate.any { it != 0 } && lessThan(candidate, modulus)) return candidate
    }
}

private fun lessThan(a: IntArray, b: IntArray): Boolean {
    for (i in 7 downTo 0) {
        if (a[i] != b[i]) return a[i].toUInt() < b[i].toUInt()
    }
    return false
}

private val N = limbsOf("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")
private val P = limbsOf("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff")
private val ONE = IntArray(8).apply { this[0] = 1 }
private val N_MINUS_ONE = N.copyOf().apply { this[0] -= 1 }
private val P_MINUS_ONE = P.copyOf().apply { this[0] -= 1 }

// Fixed values with about half their bits set, below both n and p
private val DENSE_A = limbsOf("5c1f3a9e7b2d4c6081a3e5f7092b4d6f8091a2b3c4d5e6f708192a3b4c5d6e7f")
private val DENSE_B = limbsOf("3a7c91e5d40b6f2873c5e19a0d4b72f6e81c3a5b97d02e4f6a1b8c3d5e7f9012")

/** dudect's threshold for "probably not constant time" */
private const val T_THRESHOLD = 4.5

/**
 * Smallest mean-time gap, as a fraction of the random class's mean, that a sparse test counts as a leak where the probe
 * shows data-dependent timing. Measured gaps from such CPUs reach 0.6%; the batched early-exit control's is 9% or more.
 */
private const val GAP_FLOOR = 0.01

private const val SEED = 0xdec7

private const val MIN_CLASS_SAMPLES = 100

private const val PROBE_SAMPLES = 100_000

private const val SIGN_KEY_POOL_SIZE = 8

/** A field multiply takes about 100 ns, close to the timer's overhead, so time 16 per sample */
private const val FIELD_BATCH = 16
