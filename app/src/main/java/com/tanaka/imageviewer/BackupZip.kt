package com.tanaka.imageviewer

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * バックアップ ZIP（無圧縮 STORED）のストリーミング書き出し/読み込み。Android 依存なし。
 * 形式: backup.json + images/<id>.<ext>（Web 版・1.0.x と同じ）
 */
object BackupZip {
    private const val BUF = 1 shl 16

    fun write(out: OutputStream, manifest: ByteArray, files: List<Pair<String, File>>, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val total = manifest.size + files.sumOf { it.second.length() }
        var done = 0L
        val zos = ZipOutputStream(BufferedOutputStream(out, BUF))
        zos.setMethod(ZipOutputStream.STORED)
        fun stored(name: String, size: Long, crc: Long) = ZipEntry(name).apply {
            method = ZipEntry.STORED; this.size = size; compressedSize = size; this.crc = crc
        }
        val crc = CRC32().apply { update(manifest) }
        zos.putNextEntry(stored("backup.json", manifest.size.toLong(), crc.value))
        zos.write(manifest); zos.closeEntry()
        done += manifest.size; onProgress(done, total)
        val buf = ByteArray(BUF)
        for ((name, f) in files) {
            val c = CRC32()
            f.inputStream().use { i -> while (true) { val n = i.read(buf); if (n < 0) break; c.update(buf, 0, n) } }
            zos.putNextEntry(stored(name, f.length(), c.value))
            f.inputStream().use { i ->
                while (true) { val n = i.read(buf); if (n < 0) break; zos.write(buf, 0, n); done += n; onProgress(done, total) }
            }
            zos.closeEntry()
        }
        zos.finish(); zos.flush()
    }

    /** 各エントリを順に渡す。data はエントリ終端までしか読めず、close しても ZIP は閉じない */
    fun read(input: InputStream, onEntry: (String, InputStream) -> Unit) {
        val z = ZipInputStream(BufferedInputStream(input, BUF))
        z.use {
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) onEntry(e.name, object : FilterInputStream(z) { override fun close() {} })
                z.closeEntry()
            }
        }
    }
}
