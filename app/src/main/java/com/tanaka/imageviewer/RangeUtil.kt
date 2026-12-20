package com.tanaka.imageviewer

import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream

/** HTTP Range（RFC 7233 の単一レンジ）解釈。Android 依存なし → JVM 単体テスト可能 */
object RangeUtil {
    sealed class Result {
        object Full : Result()
        data class Partial(val start: Long, val end: Long) : Result() { val length get() = end - start + 1 }
        object Unsatisfiable : Result()
    }

    fun parse(header: String?, length: Long): Result {
        if (header.isNullOrBlank()) return Result.Full
        val h = header.trim()
        if (!h.startsWith("bytes=", ignoreCase = true)) return Result.Full
        val spec = h.substring(6).split(',')[0].trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return Result.Full
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        return try {
            if (a.isEmpty()) {                       // bytes=-N（末尾 N バイト）
                if (b.isEmpty()) return Result.Full
                val n = b.toLong()
                if (n <= 0 || length == 0L) return Result.Unsatisfiable
                Result.Partial(maxOf(0L, length - n), length - 1)
            } else {
                val start = a.toLong()
                if (start < 0) return Result.Full
                if (start >= length) return Result.Unsatisfiable
                val end = if (b.isEmpty()) length - 1 else minOf(b.toLong(), length - 1)
                if (end < start) Result.Full else Result.Partial(start, end)
            }
        } catch (e: NumberFormatException) {
            Result.Full
        }
    }

    /** ファイルの一部だけを読む InputStream（全体をメモリに載せない） */
    fun openSlice(f: File, start: Long, length: Long): InputStream {
        val fis = FileInputStream(f)
        fis.channel.position(start)
        return LimitedInputStream(fis, length)
    }

    class LimitedInputStream(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val r = super.read()
            if (r >= 0) remaining--
            return r
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }
        override fun skip(n: Long): Long {
            val s = super.skip(minOf(n, remaining)); remaining -= s; return s
        }
        override fun available(): Int = minOf(super.available().toLong(), remaining).toInt()
        override fun markSupported() = false
    }
}
