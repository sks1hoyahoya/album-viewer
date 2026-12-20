package com.tanaka.imageviewer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveZipTest {
    private val sjis: Charset = Charset.forName("MS932")
    private fun img(n: Int) = ByteArray(3000 + n) { ((it * 7 + n) % 251).toByte() }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }

    private fun tmp(bytes: ByteArray): File = File.createTempFile("arc", ".zip").apply { writeBytes(bytes); deleteOnExit() }

    /** 名前のバイト列を直接指定できる ZIP 作成（文字コード・フラグ・暗号化フラグのテスト用） */
    class RawZip {
        class E(val name: ByteArray, val data: ByteArray, val flags: Int, val deflate: Boolean, val forceUtf8Flag: Boolean)
        val list = ArrayList<E>()
        fun add(name: String, data: ByteArray, cs: Charset = Charsets.UTF_8, utf8Flag: Boolean = cs == Charsets.UTF_8, deflate: Boolean = true, encrypted: Boolean = false) {
            var f = if (utf8Flag) 0x800 else 0
            if (encrypted) f = f or 1
            list.add(E(name.toByteArray(cs), data, f, deflate, utf8Flag))
        }
        fun addRaw(name: ByteArray, data: ByteArray, flags: Int) = list.add(E(name, data, flags, true, false))
        fun bytes(): ByteArray {
            val out = ByteArrayOutputStream(); val cd = ByteArrayOutputStream()
            fun w16(o: ByteArrayOutputStream, v: Int) { o.write(v and 0xff); o.write((v shr 8) and 0xff) }
            fun w32(o: ByteArrayOutputStream, v: Long) { for (i in 0 until 4) o.write(((v shr (8 * i)) and 0xff).toInt()) }
            for (e in list) {
                val crc = CRC32().apply { update(e.data) }.value
                val comp = if (e.deflate) { val d = Deflater(6, true); d.setInput(e.data); d.finish(); val b = ByteArrayOutputStream(); val buf = ByteArray(4096); while (!d.finished()) { val n = d.deflate(buf); b.write(buf, 0, n) }; d.end(); b.toByteArray() } else e.data
                val off = out.size().toLong()
                w32(out, 0x04034b50); w16(out, 20); w16(out, e.flags); w16(out, if (e.deflate) 8 else 0); w16(out, 0); w16(out, 0x21)
                w32(out, crc); w32(out, comp.size.toLong()); w32(out, e.data.size.toLong()); w16(out, e.name.size); w16(out, 0)
                out.write(e.name); out.write(comp)
                w32(cd, 0x02014b50); w16(cd, 20); w16(cd, 20); w16(cd, e.flags); w16(cd, if (e.deflate) 8 else 0); w16(cd, 0); w16(cd, 0x21)
                w32(cd, crc); w32(cd, comp.size.toLong()); w32(cd, e.data.size.toLong()); w16(cd, e.name.size); w16(cd, 0); w16(cd, 0)
                w16(cd, 0); w16(cd, 0); w32(cd, 0); w32(cd, off); cd.write(e.name)
            }
            val cdOff = out.size().toLong(); val cdBytes = cd.toByteArray(); out.write(cdBytes)
            w32(out, 0x06054b50); w16(out, 0); w16(out, 0); w16(out, list.size); w16(out, list.size); w32(out, cdBytes.size.toLong()); w32(out, cdOff); w16(out, 0)
            return out.toByteArray()
        }
    }

    private fun read(bytes: ByteArray): Pair<RandomAccessFile, List<ArchiveZip.Entry>> {
        val raf = RandomAccessFile(tmp(bytes), "r")
        return raf to ArchiveZip.readEntries(raf)
    }

    private fun extractBytes(raf: RandomAccessFile, e: ArchiveZip.Entry): ByteArray = ByteArrayOutputStream().also { ArchiveZip.extract(raf, e, it) }.toByteArray()

    @Test fun normalZipDeflateAndStored() {
        val a = img(1); val b = img(2); val v = ByteArray(200_000) { (it % 97).toByte() }
        val z = RawZip().apply { add("a.jpg", a); add("b.png", b, deflate = false); add("c.mp4", v) }
        val (raf, es) = read(z.bytes())
        assertEquals(listOf("a.jpg", "b.png", "c.mp4"), es.map { it.name })
        assertArrayEquals(a, extractBytes(raf, es[0]))
        assertArrayEquals(b, extractBytes(raf, es[1]))
        assertArrayEquals(v, extractBytes(raf, es[2]))
        // java.util.zip で作った ZIP も読める
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { zo -> zo.putNextEntry(ZipEntry("x/1.jpg")); zo.write(a); zo.closeEntry(); zo.putNextEntry(ZipEntry("x/")); zo.closeEntry() }
        val (r2, e2) = read(bo.toByteArray())
        assertEquals(2, e2.size); assertTrue(e2[1].isDirectory)
        assertArrayEquals(a, extractBytes(r2, e2[0]))
    }

    @Test fun japaneseShiftJisNames() {
        val z = RawZip().apply { add("写真/桜の画像1.jpg", img(1), sjis); add("写真/桜の画像2.jpg", img(2), sjis); add("動画テスト.mp4", img(3), sjis) }
        val (_, es) = read(z.bytes())
        assertEquals(listOf("写真/桜の画像1.jpg", "写真/桜の画像2.jpg", "動画テスト.mp4"), es.map { it.name })
    }

    @Test fun japaneseUtf8WithoutFlagAndWithFlag() {
        val (_, e1) = read(RawZip().apply { add("旅行/京都.jpg", img(1), utf8Flag = false); add("旅行/奈良.jpg", img(2), utf8Flag = false) }.bytes())
        assertEquals(listOf("旅行/京都.jpg", "旅行/奈良.jpg"), e1.map { it.name })
        val (_, e2) = read(RawZip().apply { add("旅行/京都.jpg", img(1)); add("ascii.png", img(2), utf8Flag = false) }.bytes())
        assertEquals(listOf("旅行/京都.jpg", "ascii.png"), e2.map { it.name })
    }

    @Test fun backslashPathsNormalized() {
        val (_, es) = read(RawZip().apply { add("dir\\sub\\1.jpg", img(1)) }.bytes())
        assertEquals("dir/sub/1.jpg", es[0].name)
    }

    @Test fun nestedFoldersJunkAndNonMediaSkipped() {
        val z = RawZip().apply {
            add("album/", ByteArray(0))
            add("album/ch1/1.jpg", img(1)); add("album/ch1/2.jpg", img(2))
            add("album/ch2/1.png", img(3)); add("album/movie.MP4", img(4))
            add("__MACOSX/album/._1.jpg", img(5)); add("album/ch1/._2.jpg", img(6)); add("album/.DS_Store", img(7))
            add("album/readme.txt", "hello".toByteArray()); add("album/empty.jpg", ByteArray(0))
            add("Thumbs.db", img(8))
        }
        val (_, es) = read(z.bytes())
        val p = ArchiveZip.plan(es)
        assertEquals(listOf("album/ch1/1.jpg", "album/ch1/2.jpg", "album/ch2/1.png", "album/movie.MP4"), p.media.map { it.name })
        assertEquals(1, p.skippedNonMedia)
        assertEquals(0, p.skippedUnsafe)
        assertTrue(p.skippedJunk >= 4)
        assertFalse(p.isBackup)
    }

    @Test fun naturalNumericSort() {
        val names = listOf("10.jpg", "2.jpg", "1.jpg", "b/1.jpg", "a/10.jpg", "a/2.jpg", "a/1.jpg", "IMG_0003.jpg", "IMG_0002.jpg")
        val z = RawZip().apply { names.forEach { add(it, img(1)) } }
        val (_, es) = read(z.bytes())
        assertEquals(listOf("1.jpg", "2.jpg", "10.jpg", "a/1.jpg", "a/2.jpg", "a/10.jpg", "b/1.jpg", "IMG_0002.jpg", "IMG_0003.jpg"),
            ArchiveZip.plan(es).media.map { it.name })
        assertTrue(ArchiveZip.naturalCompare("p2.jpg", "p10.jpg") < 0)
        assertTrue(ArchiveZip.naturalCompare("A1.jpg", "a2.jpg") < 0)
    }

    @Test fun zipSlipProtection() {
        val z = RawZip().apply {
            add("../../evil.jpg", img(1)); add("ok/../../../x.jpg", img(2)); add("/abs/path.jpg", img(3))
            add("C:/win.jpg", img(4)); add("..\\..\\win2.jpg", img(5)); add("good/..x.jpg", img(6)); add("safe/1.jpg", img(7))
        }
        val (_, es) = read(z.bytes())
        val p = ArchiveZip.plan(es)
        assertEquals(listOf("good/..x.jpg", "safe/1.jpg"), p.media.map { it.name })
        assertEquals(5, p.skippedUnsafe)
        assertTrue(ArchiveZip.isUnsafePath("a/.."))
        assertFalse(ArchiveZip.isUnsafePath("a..b/..c.jpg"))
    }

    @Test fun passwordProtectedDetected() {
        val z = RawZip().apply { add("1.jpg", img(1), encrypted = true); add("2.jpg", img(2), encrypted = true) }
        val (raf, es) = read(z.bytes())
        assertTrue(es.all { it.encrypted })
        try { extractBytes(raf, es[0]); fail("should fail") } catch (e: ArchiveZip.ArchiveError) { assertEquals("password", e.why) }
    }

    @Test fun corruptAndNonZip() {
        try { read("this is not a zip file at all........".toByteArray()); fail() } catch (e: ArchiveZip.ArchiveError) { assertEquals("notzip", e.why) }
        val good = RawZip().apply { add("1.jpg", img(1)) }.bytes()
        // 圧縮データを壊す（ローカルヘッダ直後）
        val bad = good.copyOf(); val pos = 30 + "1.jpg".length + 3; bad[pos] = (bad[pos].toInt() xor 0x5a).toByte()
        val (raf, es) = read(bad)
        try { extractBytes(raf, es[0]); fail("corrupt data should be detected") } catch (e: Exception) { /* corrupt / 展開エラー */ }
        // 途中で切れた ZIP
        try { read(good.copyOf(good.size / 2)); fail() } catch (e: ArchiveZip.ArchiveError) { assertEquals("notzip", e.why) } catch (e: Exception) {}
    }

    @Test fun backupZipRecognised() {
        val (_, es) = read(javaClass.classLoader!!.getResourceAsStream("js-backup-video.zip")!!.readBytes())
        assertTrue(ArchiveZip.plan(es).isBackup)
        val (_, es2) = read(javaClass.classLoader!!.getResourceAsStream("js-backup.zip")!!.readBytes())
        assertTrue(ArchiveZip.plan(es2).isBackup)
    }

    @Test fun albumNameFromFileName() {
        assertEquals("旅行写真", ArchiveZip.albumNameFor("旅行写真.zip"))
        assertEquals("a.b", ArchiveZip.albumNameFor("a.b.ZIP"))
        assertEquals("ZIPのアルバム", ArchiveZip.albumNameFor(".zip"))
    }

    // ---------- extract: バッファ使い回し + seek 1回 ----------
    /** 64KB を何度も超える大きさのデータ（圧縮しにくいものと、よく縮むもの） */
    private fun bigNoisy(n: Int, seed: Int) = ByteArray(n) { ((it * 31 + (it shr 7) * 17 + seed) % 256).toByte() }
    private fun bigCompressible(n: Int) = ByteArray(n) { (it / 1000 % 7).toByte() }

    private fun extractWith(raf: RandomAccessFile, e: ArchiveZip.Entry, buf: ByteArray, obuf: ByteArray?): Pair<ByteArray, Long> {
        val bo = ByteArrayOutputStream()
        val w = ArchiveZip.extract(raf, e, bo, buf, obuf)
        return bo.toByteArray() to w
    }

    @Test fun extractReusedBuffersMultiChunkStoredAndDeflated() {
        val storedNoisy = bigNoisy(300_000, 1)        // STORED, 64KB 超 → 読み込みループが複数回まわる
        val defNoisy = bigNoisy(500_000, 2)           // DEFLATED, 圧縮後も 64KB 超
        val defFlat = bigCompressible(1_000_000)     // DEFLATED, よく縮む
        val storedFlat = bigCompressible(200_000)    // STORED
        val small = img(3)
        val z = RawZip().apply {
            add("1.jpg", storedNoisy, deflate = false)
            add("2.mp4", defNoisy)
            add("3.png", defFlat)
            add("4.jpg", storedFlat, deflate = false)
            add("5.jpg", small)
            add("6.jpg", ByteArray(1) { 7 })          // 1 バイト
        }
        val expect = listOf(storedNoisy, defNoisy, defFlat, storedFlat, small, ByteArray(1) { 7 })
        val (raf, es) = read(z.bytes())
        assertEquals(listOf(0, 8, 8, 0, 8, 8), es.map { it.method })
        // MediaRepo と同じように、バッファを1組だけ確保して全エントリで使い回す（順番を逆にしても、同じものを続けても正しい）
        val buf = ByteArray(1 shl 16); val obuf = ByteArray(1 shl 16)
        for (order in listOf(es.indices.toList(), es.indices.reversed().toList(), listOf(1, 1, 0, 0, 2, 3, 5, 4))) {
            for (k in order) {
                val (got, w) = extractWith(raf, es[k], buf, obuf)
                assertArrayEquals("entry $k", expect[k], got)
                assertEquals(expect[k].size.toLong(), w)
                // 既定引数（呼び出しごとに確保）の結果とも一致
                assertArrayEquals(extractBytes(raf, es[k]), got)
            }
        }
        // obuf を渡さない（deflate のときだけ内部で確保）場合も同じ
        for (k in es.indices) assertArrayEquals(expect[k], extractWith(raf, es[k], ByteArray(1 shl 16), null).first)
        // 小さいバッファでも正しく読める（複数回ループ）
        for (k in es.indices) assertArrayEquals(expect[k], extractWith(raf, es[k], ByteArray(1000), ByteArray(777)).first)
    }

    @Test fun extractReusedBuffersStillDetectCorruption() {
        val data = bigNoisy(300_000, 5)
        for (deflate in listOf(false, true)) {
            val good = RawZip().apply { add("a.jpg", img(1)); add("big.mp4", data, deflate = deflate); add("z.jpg", img(2)) }.bytes()
            val (raf0, es0) = read(good)
            val en = es0[1]
            // 2つ目のエントリの圧縮データ（先頭から 64KB より後ろ）を1バイト壊す
            val bad = good.copyOf()
            // STORED は 64KB より後ろ、DEFLATED は圧縮データの真ん中を壊す
            val at = en.localOffset.toInt() + 30 + "big.mp4".length + (if (deflate) (en.csize / 2).toInt() else 150_000)
            assertTrue(at < good.size)
            bad[at] = (bad[at].toInt() xor 0x5a).toByte()
            val (raf, es) = read(bad)
            val buf = ByteArray(1 shl 16); val obuf = ByteArray(1 shl 16)
            // 前後のエントリは使い回しバッファでも正しい
            assertArrayEquals(img(1), extractWith(raf, es[0], buf, obuf).first)
            try { extractWith(raf, es[1], buf, obuf); fail("corrupt data should be detected (deflate=$deflate)") } catch (e: ArchiveZip.ArchiveError) { /* corrupt */ }
            assertArrayEquals(img(2), extractWith(raf, es[2], buf, obuf).first)
            raf0.close()
        }
    }
}
