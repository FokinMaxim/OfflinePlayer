package com.example.offlineplayer.download

import com.example.offlineplayer.data.Preparation
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ToolOwnerTest {
    @Test fun `19 cancelled lookup shares initialization and update waits for the current client`() = runTest {
        val unpack = CompletableDeferred<Unit>()
        val lookup = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val tools = ToolOwner(backgroundScope) { events += "unpack"; unpack.await() }
        val first = launch { tools.use { events += "cancelled" } }
        runCurrent()
        first.cancel()
        val second = launch { tools.use { events += "lookup"; lookup.await() } }
        unpack.complete(Unit)
        runCurrent()
        val third = launch { tools.update { events += "update" } }
        runCurrent()
        assertEquals(listOf("unpack", "lookup"), events)
        lookup.complete(Unit)
        second.join()
        third.join()
        assertEquals(listOf("unpack", "lookup", "update"), events)
    }

    @Test fun `failed preparation can be retried`() = runTest {
        var count = 0
        val owner = Preparation(backgroundScope) { if (++count == 1) throw IOException() else count }
        assertTrue(runCatching { owner.await() }.isFailure)
        assertEquals(2, owner.await())
        assertEquals(2, owner.await())
    }
}
