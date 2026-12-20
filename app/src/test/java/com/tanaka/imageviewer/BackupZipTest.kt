package com.tanaka.imageviewer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile

class BackupZipTest {
    @Test fun roundTrip() {
        val dir = createTempDir()
        val a = File(dir, "a.jpg").apply { writeBytes(ByteArray(200000) { (it % 256).toByte() }) }
        val b = File(dir, "b.mp4").apply { writeBytes(ByteArray(1_500_000) { (it * 31 % 256).toByte() }) }
        val manifest = """{"app":"album-viewer","version":2}""".toByteArray()
        val out = ByteArrayOutputStream()
        var last = 0L
        BackupZip.write(out, manifest, listOf("images/a.jpg" to a, "images/b.mp4" to b)) { d, _ -> last = d }
        assertEquals(manifest.size + a.length() + b.length(), last)
        val got = LinkedHashMap<String, ByteArray>()
        BackupZip.read(ByteArrayInputStream(out.toByteArray())) { n, s -> got[n] = s.readBytes() }
        assertEquals(listOf("backup.json", "images/a.jpg", "images/b.mp4"), got.keys.toList())
        assertArrayEquals(manifest, got["backup.json"])
        assertArrayEquals(a.readBytes(), got["images/a.jpg"])
        assertArrayEquals(b.readBytes(), got["images/b.mp4"])
        // 標準の ZipFile でも読める（無圧縮）
        val zf = File(dir, "x.zip").apply { writeBytes(out.toByteArray()) }
        ZipFile(zf).use { z -> assertEquals(0, z.getEntry("images/b.mp4").method); assertEquals(3, z.size()) }
        dir.deleteRecursively()
    }
}

class JsZipCompatTest {
    /** Web版/1.0.x が JS で作った ZIP をネイティブの読み込みで読めること */
    @Test fun readsZipBuiltByWebApp() {
        val s = javaClass.classLoader!!.getResourceAsStream("js-backup.zip")
        val names = ArrayList<String>(); var json = ""
        BackupZip.read(s) { n, d -> names.add(n); val b = d.readBytes(); if (n == "backup.json") json = String(b) else assert(b.isNotEmpty()) }
        assertEquals("backup.json", names[0])
        assert(json.contains("album-viewer"))
        assert(names.size > 1)
    }

    /** v1.1 Web版が作った「動画入り」ZIP（MP4 2本）をネイティブで読めること */
    @Test fun readsVideoZipBuiltByWebApp() {
        val s = javaClass.classLoader!!.getResourceAsStream("js-backup-video.zip")
        val sizes = HashMap<String, Int>(); var json = ""
        BackupZip.read(s) { n, d -> val b = d.readBytes(); sizes[n] = b.size; if (n == "backup.json") json = String(b) }
        assertEquals(2, sizes.keys.count { it.endsWith(".mp4") })
        assert(sizes.filterKeys { it.endsWith(".mp4") }.values.all { it > 1000 })
        assert(json.contains("\"kind\":\"video\""))
    }
}
