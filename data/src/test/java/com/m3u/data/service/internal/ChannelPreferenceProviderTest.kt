package com.m3u.data.service.internal

import com.jakewharton.disklrucache.DiskLruCache
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChannelPreferenceProviderTest {
    private val directory: File = createTempDirectory("channel-preferences").toFile()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    @Test
    fun `what an earlier version of the app stored is kept`() {
        DiskLruCache.open(directory, 153, 3, 1024L).use { it.write("film", "60000/120000/false") }

        repeat(2) {
            openPreferenceCache(directory).use { assertEquals("60000/120000/false", it.read("film")) }
        }
    }

    @Test
    fun `each title keeps its own position`() {
        openPreferenceCache(directory).use {
            it.write("x", "1")
            it.write("y", "2")
        }

        openPreferenceCache(directory).use {
            assertEquals("1", it.read("x"))
            assertEquals("2", it.read("y"))
        }
    }

    @Test
    fun `a damaged journal starts again`() {
        directory.resolve("journal").writeText("nonsense")

        openPreferenceCache(directory).use {
            assertNull(it.read("film"))
            it.write("film", "1")
            assertEquals("1", it.read("film"))
        }
    }

    private fun DiskLruCache.write(key: String, value: String) {
        val editor = edit(key)
        repeat(3) { editor.set(it, value) }
        editor.commit()
    }

    private fun DiskLruCache.read(key: String): String? = get(key)?.use { it.getString(0) }
}
