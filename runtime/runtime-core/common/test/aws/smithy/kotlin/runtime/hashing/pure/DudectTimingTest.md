# Timing tests across CPU architectures

`DudectTimingTest` checks that the pure-Kotlin P-256 ECDSA code takes the same time whatever its secret inputs are.
Each test times an operation on a fixed input and on fresh random inputs, then compares the two timing distributions
with Welch's t-test (the [dudect](https://github.com/oreparaz/dudect) method). The code itself only uses branch-free,
table-free arithmetic, but the tests run on real CPUs, and some CPUs time the same instructions differently depending
on the values they hold. This page describes what was found when the suite ran on many CPU designs, and how the suite
deals with it.

## CPUs tested

The suite ran on these CPU designs, all as optimized linuxX64 or linuxArm64 binaries on Amazon Linux 2023, pinned to
one core.

| Core design | EC2 instance used | Result with the plain \|t\| rule |
|---|---|---|
| Intel Skylake-SP | `m5` | pass |
| Intel Cascade Lake | `m5n` | pass |
| Intel Ice Lake-SP | `m6i` (VM and bare metal) | sparse-input tests fail, unless DOIT mode is on |
| Intel Sapphire Rapids | `m7i` | pass |
| Intel Granite Rapids | `m8i` | pass |
| AMD Zen 1 to Zen 3 | `m5a`, `c5a`, `m6a` | pass |
| AMD Zen 4 | `m7a` | signing with one reused key vs fresh random keys fails |
| AMD Zen 5 | `m8a` | pass |
| AWS Graviton2 to Graviton5 | `m6g`, `m7g`, `m8g`, `m9g` | pass |

The positive controls (a variable-time double-and-add, and an early-exit zero check) were caught on every CPU.

## Complexities

### 1. The timer can add its own data-dependent gap

A timer read that doesn't wait for earlier instructions measures part of the code around it, and how much it measures
can depend on the data in flight. With `clock_gettime` (which Kotlin/Native's `TimeSource.Monotonic` uses), the same
compiled code that times cleanly with a serialized cycle counter showed |t| values of 27 to 49 on Ice Lake.

So the native tests read the counter through `dudectTimer.def`:

- x86-64: `lfence; rdtsc` to start and `rdtscp; lfence` to end. The TSC ticks at a fixed rate, not at the core's
  current clock speed.
- arm64: `isb; mrs cntvct_el0`. This counter ticks far slower than the TSC (tens of MHz), so short operations rely on
  batching. The controls still pass on every Graviton tested.
- Kotlin/JVM uses `System.nanoTime()`, and wasmJs uses `TimeSource.Monotonic`. Neither is serialized.

### 2. Intel CPUs from Ice Lake on time mostly-zero values differently

On Ice Lake, operations whose fixed input is mostly zero (k = 2^252 for k * G, the field inverse of 1, a chain of
squarings of 1, multiplying 0 by 0) ran a little faster than the same operations on random inputs. The gap is small,
0.04% to 0.6% of the operation's time, but over 100,000 samples it gives |t| values of 10 to 60. Dense fixed inputs
pass every time.

Intel documents this class of behavior: from Ice Lake on, instruction timing may depend on data values unless
[data operand independent timing (DOIT) mode](https://www.intel.com/content/www/us/en/developer/articles/technical/software-security-guidance/best-practices/data-operand-independent-timing-isa-guidance.html)
is on. DOIT mode is bit 0 of the `IA32_UARCH_MISC_CTL` MSR (0x1b01). Linux leaves it off by default. Setting it
removed every Ice Lake gap, both on bare metal and inside an EC2 VM, where root can set the MSR and the host applies
it. Sapphire Rapids and Granite Rapids passed without it.

Things that were checked and ruled out as the cause:

| Suspect | How it was checked | Finding |
|---|---|---|
| The compiled Kotlin code | Its machine code, copied into a C harness with a serialized timer | No gap |
| A single instruction (`imul`, `mul`, `adc`, stores) | Dependent-chain microbenchmarks on 0/1 vs random operands | No gap |
| Branches or memory lookups on secret data | Every conditional jump in the field code mapped to its source line | All are bounds checks, GC safepoints and loop counters |
| Garbage collection | A test binary built with the no-op GC | Gap stays |
| Zero-store elimination | L2 silent-eviction counters; microcode 0xd000433 | Turned off by microcode, and the counters show no zero-value effect |

Two things make the gap easier to see without causing it: the per-step heap allocations in the field code (with the
system allocator, some tests stopped showing the gap), and the timer problem above. Intel's DOIT documentation lists
plain adds, multiplies and moves as already constant-time, yet turning DOIT on removed the gap, so DOIT mode on Ice
Lake also turns off some optimization that isn't publicly described.

### 3. AMD Zen 4 is faster when the same key comes back every sample

On Zen 4, signing with one fixed key was 0.01% to 0.02% faster than signing with a fresh random key each sample. Two
different fixed dense keys timed the same, and so did the key-dependent stages of signing tested on their own. So the
CPU reacts to the key being reused across samples (most likely through caching or prediction), not to its value. So
no signing class gets a fresh key every sample: one test compares key = 1 with keys drawn from a pool of 8 random keys,
and the other compares two fixed dense keys.

### 4. Core-cycle counts inside a VM didn't match bare metal

Timed in core cycles (`rdpmc`) instead of TSC ticks, most of the Ice Lake gap disappeared inside an EC2 VM but not on
bare metal. Results from core-cycle counters in a VM shouldn't be used to tell clock-speed effects from instruction
timing effects.

## How the suite handles this

```
CI: .github/scripts/dudect-doit.sh enable  ->  DUDECT_DOIT = enabled | unsupported | unavailable
first test that needs it: probe (32 squarings mod p: 1 vs dense)  ->  clean | gap
each test: pick a gate  ->  run  ->  print one DUDECT line with |t|, gaps and gate
CI: .github/scripts/dudect-doit.sh disable  ->  DUDECT_DOIT = restored
```

1. **Turn DOIT on where possible.** The script needs Linux on an Intel x86-64 CPU that reports DOIT (bit 12 of
   `IA32_ARCH_CAPABILITIES`), passwordless `sudo`, and the `msr` module. It sets the bit on every CPU where it was off,
   reads it back, and remembers which CPUs it changed. `disable` clears only those, and fails the job if it can't.
2. **Probe.** The probe times the same chain on two fixed values, 1 and a dense value, so only the values differ. A gap
   means this CPU, as it's set up now, times mostly-zero values differently. It runs once per test process, before
   the first test that reads it.
3. **Gate.** Tests whose fixed input is sparse and that failed on Ice Lake pass `sparse = true`: k * G with
   k = 2^252, the field inverse of 1, and multiplying 0 by 0. Signing, k * G with k = 1 and the scalar inverse of 1
   never failed there, so they keep the plain rule.

   | Test | Probe clean, or not an Intel x86-64 CPU | Probe shows a gap on an Intel x86-64 CPU |
   |---|---|---|
   | Dense or edge inputs, signing, other sparse inputs | \|t\| rule | \|t\| rule |
   | `sparse = true` tests | \|t\| rule | fails only if one crop has both \|t\| over 4.5 and a gap over 1% |
   | Positive controls | must be caught | must be caught, with both in one crop |
   | `testDoitModeRemovesProbeGap` | fails if `DUDECT_DOIT=enabled` and the probe shows a gap | same |
   | `testProbeGapIsBelowFloor` | fails if the probe's own gap is over 1% | same |

The gap is checked per crop. Cropping drops the slowest samples, which also shrinks a gap, so the crop with the
largest |t| can show a smaller gap than the whole set.

The 1% floor sits between the largest gap measured on an affected CPU (0.6%) and the smallest gap of a positive
control (9%, the batched early-exit check).

## Limits

- Where the floor applies, a real leak in a `sparse = true` test smaller than 1% of the operation's time goes unseen.
  The other tests keep the plain rule everywhere.
- The probe uses the production squaring code. A real leak in squaring on mostly-zero values would also show as a
  probe gap and switch on the floor. If that leak is over 1%, `testProbeGapIsBelowFloor` fails. If it's under 1%, it
  goes unseen on Intel x86-64 CPUs. On other CPUs the floor never applies, so the sparse tests still catch it.
- The signing tests check key = 1, eight random keys and two dense keys, not every key.
- Arm's data-independent timing bit (`PSTATE.DIT`) isn't set. The Graviton CPUs tested passed without it.
- DOIT mode is set per CPU. A VM's vCPU can move between host cores. The setting held in every run, but that wasn't
  tested on purpose.
- Each write to `IA32_UARCH_MISC_CTL` makes the kernel log a warning about an unrecognized MSR write and mark itself
  tainted. Under kernel lockdown (for example with Secure Boot) or `msr.allow_writes=off`, the write is refused and
  the script reports `unavailable`.
- Not run in CI: linuxArm64, mingwX64, Apple targets other than macosArm64, and wasmJs. linuxArm64 was run by hand on
  the Graviton CPUs above.

## Running locally

```
./gradlew -Pdudect :runtime:runtime-core:jvmTest -i
./gradlew -Pdudect :runtime:runtime-core:dudectReleaseLinuxX64
```

To turn DOIT on for one command (Linux, Intel, root) and restore it after, even if the command fails or is
interrupted:

```
.github/scripts/dudect-doit.sh run -- ./gradlew -Pdudect :runtime:runtime-core:dudectReleaseLinuxX64
```

On a busy machine, pin the test binary to one core with `taskset -c <cpu>`. The first `DUDECT | host` line shows what
the run found: the `DUDECT_DOIT` value, whether the CPU is Intel x86-64, the timer unit, the probe's |t|, and which
gate the sparse tests use.
