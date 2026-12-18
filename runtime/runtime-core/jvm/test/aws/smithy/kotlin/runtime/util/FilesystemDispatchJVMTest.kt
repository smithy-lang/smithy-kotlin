/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.smithy.kotlin.runtime.util

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse

/**
 * Verifies that the suspending [Filesystem] API does not run blocking work on the caller's thread.
 */
class FilesystemDispatchJVMTest {
    // A FIFO blocks open() until the other end opens it. The test runs on a single-threaded event loop: if the
    // provider blocked that thread, the coroutine opening the other end could never run and the loop would hang.
    private fun assertDoesNotBlockCaller(
        block: suspend (fifo: String) -> Unit,
        otherEnd: (fifo: File) -> Unit,
    ) {
        if (PlatformProvider.System.osInfo().family == OsFamily.Windows) return
        val dir = Files.createTempDirectory("fifo-test")
        val fifo = dir.resolve("fifo").toFile()
        check(ProcessBuilder("mkfifo", fifo.absolutePath).start().waitFor() == 0) { "mkfifo failed" }

        var failure: Throwable? = null
        val rescued = AtomicBoolean(false)
        // Daemon threads so a regression can never keep the test JVM alive
        val loop = thread(isDaemon = true) {
            try {
                runBlocking {
                    val op = async { block(fifo.absolutePath) }
                    delay(100) // lets op start; it only yields this thread if it moved off it
                    // After a rescue the other end was already opened; opening it again would have no peer and hang
                    if (!rescued.get()) otherEnd(fifo)
                    op.await()
                }
            } catch (t: Throwable) {
                failure = t
            }
        }

        loop.join(10_000)
        val blocked = loop.isAlive
        if (blocked) {
            // Unblock the stuck thread by opening the other end ourselves
            rescued.set(true)
            val rescuer = thread(isDaemon = true) {
                try {
                    otherEnd(fifo)
                } catch (_: Throwable) {
                    // best effort: only unblocks the stuck thread
                }
            }
            loop.join(10_000)
            rescuer.join(10_000)
        }
        fifo.delete()
        Files.delete(dir)

        assertFalse(blocked, "file IO blocked the calling thread")
        failure?.let { throw it }
    }

    @Test
    fun testSystemReadFileOrNullDoesNotBlockCaller() = assertDoesNotBlockCaller(
        block = { assertContentEquals("hi".encodeToByteArray(), PlatformProvider.System.readFileOrNull(it)) },
        otherEnd = { it.writeBytes("hi".encodeToByteArray()) },
    )

    // readFile is a Filesystem default that PlatformProvider.System does not override
    @Test
    fun testSystemReadFileDoesNotBlockCaller() = assertDoesNotBlockCaller(
        block = { assertContentEquals("hi".encodeToByteArray(), PlatformProvider.System.readFile(it)) },
        otherEnd = { it.writeBytes("hi".encodeToByteArray()) },
    )

    @Test
    fun testSystemWriteFileDoesNotBlockCaller() = assertDoesNotBlockCaller(
        block = { PlatformProvider.System.writeFile(it, "hi".encodeToByteArray()) },
        otherEnd = { assertContentEquals("hi".encodeToByteArray(), it.readBytes()) },
    )
}
