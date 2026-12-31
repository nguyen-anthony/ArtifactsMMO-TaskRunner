package com.artifactsmmo.server.api

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ImageCacheTest {
    private val png = byteArrayOf(1, 2, 3)

    @Test fun `fetches once then serves from disk`() = runTest {
        val dir = Files.createTempDirectory("img")
        var calls = 0
        val cache = ImageCache(dir, { _, _ -> calls++; png })
        assertContentEquals(png, cache.get("items", "copper_ore"))
        assertContentEquals(png, cache.get("items", "copper_ore"))
        assertEquals(1, calls)
        // A fresh cache (restart) still uses the file on disk.
        assertContentEquals(png, ImageCache(dir, { _, _ -> error("no fetch") }).get("items", "copper_ore"))
    }

    @Test fun `concurrent requests share one fetch`() = runTest {
        var calls = 0
        val cache = ImageCache(Files.createTempDirectory("img"), { _, _ -> calls++; delay(100); png })
        List(5) { async { cache.get("items", "ash_wood") } }.awaitAll()
        assertEquals(1, calls)
    }

    @Test fun `misses are remembered until they expire`() = runTest {
        var now = 0L
        var calls = 0
        val cache = ImageCache(Files.createTempDirectory("img"), { _, _ -> calls++; null }, clock = { now }, missTtlMillis = 1000)
        assertNull(cache.get("items", "nope"))
        assertNull(cache.get("items", "nope"))
        assertEquals(1, calls)
        now = 2000
        cache.get("items", "nope")
        assertEquals(2, calls)
    }

    @Test fun `rejects unsafe paths`() = runTest {
        val cache = ImageCache(Files.createTempDirectory("img"), { _, _ -> png })
        assertFailsWith<IllegalArgumentException> { cache.get("items", "../secret") }
        assertFailsWith<IllegalArgumentException> { cache.get("maps", "x") }
    }
}
