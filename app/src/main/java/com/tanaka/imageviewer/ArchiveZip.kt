package com.tanaka.imageviewer

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * 一般の ZIP（圧縮ファイル）を読むための軽量リーダー。Android 標準の java.util.zip だけを使う。
 *  - セントラルディレクトリから一覧を読む（データディスクリプタ付きでも可、ZIP64 対応）
 *  - ファイル名の文字コード: UTF-8 フラグ付き → UTF-8、なし → UTF-8 として厳密に読めるなら UTF-8、だめなら Shift_JIS(MS932)
 *  - パスワード付き（暗号化）エントリの検出、zip-slip 対策、不要ファイルの除外、自然順ソート
 */
object ArchiveZip {
    class ArchiveError(val why: String) : IOException(why)   // why: notzip / corrupt / unsupported

    class Entry(
        val rawName: ByteArray,
        val flags: Int,
        val method: Int,
        val crc: Long,
        val csize: Long,
        val usize: Long,
        val localOffset: Long,
        val time: Long
    ) {
        var name: String = ""
        val isDirectory: Boolean get() = name.endsWith("/") || name.endsWith("\\")
        val encrypted: Boolean get() = flags and 0x1 != 0 || flags and 0x40 != 0
    }

    private const val SIG_LOCAL = 0x04034b50
    private const val SIG_CENTRAL = 0x02014b50L
    private const val SIG_EOCD = 0x06054b50L
    private const val SIG_Z64_EOCD = 0x06064b50L
    private const val SIG_Z64_LOC = 0x07064b50L

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun u32(b: ByteArray, o: Int): Long = (u16(b, o).toLong()) or (u16(b, o + 2).toLong() shl 16)
    private fun u64(b: ByteArray, o: Int): Long = u32(b, o) or (u32(b, o + 4) shl 32)

    fun readEntries(f: RandomAccessFile): List<Entry> {
        val len = f.length()
        if (len < 22) throw ArchiveError("notzip")
        // EOCD を末尾から探す
        val tailLen = minOf(len, 22L + 65535L).toInt()
        val tail = ByteArray(tailLen)
        f.seek(len - tailLen); f.readFully(tail)
        var e = -1
        for (i in tailLen - 22 downTo 0) if (u32(tail, i) == SIG_EOCD) { e = i; break }
        if (e < 0) throw ArchiveError("notzip")
        var count = u16(tail, e + 10).toLong()
        var cdSize = u32(tail, e + 12)
        var cdOff = u32(tail, e + 16)
        val eocdPos = len - tailLen + e
        // ZIP64
        if (count == 0xffffL || cdSize == 0xffffffffL || cdOff == 0xffffffffL) {
            val locPos = eocdPos - 20
            if (locPos >= 0) {
                val loc = ByteArray(20); f.seek(locPos); f.readFully(loc)
                if (u32(loc, 0) == SIG_Z64_LOC) {
                    val z = ByteArray(56); f.seek(u64(loc, 8)); f.readFully(z)
                    if (u32(z, 0) != SIG_Z64_EOCD) throw ArchiveError("corrupt")
                    count = u64(z, 32); cdSize = u64(z, 40); cdOff = u64(z, 48)
                }
            }
        }
        if (cdOff < 0 || cdSize < 0 || cdOff + cdSize > len || cdSize > 256L * 1024 * 1024) throw ArchiveError("corrupt")
        val cd = ByteArray(cdSize.toInt())
        f.seek(cdOff); f.readFully(cd)
        val out = ArrayList<Entry>()
        var p = 0
        while (p + 46 <= cd.size && (count == 0L || out.size < count)) {
            if (u32(cd, p) != SIG_CENTRAL) { if (out.isEmpty()) throw ArchiveError("corrupt"); break }
            val flags = u16(cd, p + 8); val method = u16(cd, p + 10)
            val time = dosTime(u16(cd, p + 14), u16(cd, p + 12))
            val crc = u32(cd, p + 16)
            var csize = u32(cd, p + 20); var usize = u32(cd, p + 24)
            val nl = u16(cd, p + 28); val xl = u16(cd, p + 30); val cl = u16(cd, p + 32)
            var lo = u32(cd, p + 42)
            if (p + 46 + nl + xl + cl > cd.size) throw ArchiveError("corrupt")
            val raw = cd.copyOfRange(p + 46, p + 46 + nl)
            // ZIP64 拡張フィールド
            var x = p + 46 + nl; val xe = x + xl
            while (x + 4 <= xe) {
                val id = u16(cd, x); val sz = u16(cd, x + 2)
                if (id == 1) {
                    var q = x + 4
                    if (usize == 0xffffffffL && q + 8 <= x + 4 + sz) { usize = u64(cd, q); q += 8 }
                    if (csize == 0xffffffffL && q + 8 <= x + 4 + sz) { csize = u64(cd, q); q += 8 }
                    if (lo == 0xffffffffL && q + 8 <= x + 4 + sz) { lo = u64(cd, q) }
                }
                x += 4 + sz
            }
            out.add(Entry(raw, flags, method, crc, csize, usize, lo, time))
            p += 46 + nl + xl + cl
        }
        decodeNames(out)
        return out
    }

    // ---------- ファイル名の文字コード ----------
    private val SJIS: Charset = try { Charset.forName("MS932") } catch (_: Exception) { Charset.forName("Shift_JIS") }

    private fun strictDecode(b: ByteArray, cs: Charset): String? = try {
        cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b)).toString()
    } catch (_: CharacterCodingException) { null }

    fun decodeNames(entries: List<Entry>) {
        // UTF-8 フラグのない非 ASCII 名がすべて正しい UTF-8 なら UTF-8、1つでも壊れていれば Shift_JIS とみなす
        var sjis = false
        for (en in entries) {
            if (en.flags and 0x800 != 0) continue
            if (en.rawName.any { it < 0 } && strictDecode(en.rawName, Charsets.UTF_8) == null) { sjis = true; break }
        }
        for (en in entries) {
            val utf8 = en.flags and 0x800 != 0 || !sjis
            en.name = (if (utf8) strictDecode(en.rawName, Charsets.UTF_8) ?: String(en.rawName, SJIS) else String(en.rawName, SJIS))
                .replace('\\', '/')
        }
    }

    private fun dosTime(date: Int, time: Int): Long = try {
        val y = 1980 + (date shr 9); val mo = (date shr 5) and 15; val d = date and 31
        if (mo == 0 || d == 0) 0L
        else java.util.GregorianCalendar(y, mo - 1, d, time shr 11, (time shr 5) and 63, (time and 31) * 2).timeInMillis
    } catch (_: Exception) { 0L }

    // ---------- エントリ本体の読み出し ----------
    /** エントリの中身を out へ書き出す（展開しながら CRC を確認）。戻り値: 書き出したバイト数 */
    /**
     * エントリの中身を out へ書き出す（展開しながら CRC を確認）。戻り値: 書き出したバイト数
     * buf / obuf: 呼び出し側で使い回す 64KB バッファ（省略時はこの呼び出しの中で確保）。obuf は deflate(method 8) のときだけ使う
     */
    fun extract(f: RandomAccessFile, en: Entry, out: java.io.OutputStream, buf: ByteArray = ByteArray(1 shl 16), obuf: ByteArray? = null): Long {
        if (en.encrypted) throw ArchiveError("password")
        if (en.method != 0 && en.method != 8) throw ArchiveError("unsupported")
        val lh = ByteArray(30)
        f.seek(en.localOffset); f.readFully(lh)
        if (u32(lh, 0).toInt() != SIG_LOCAL) throw ArchiveError("corrupt")
        var pos = en.localOffset + 30 + u16(lh, 26) + u16(lh, 28)
        val end = pos + en.csize
        if (end > f.length()) throw ArchiveError("corrupt")
        val crc = CRC32()
        var written = 0L
        // 読み込みでファイルポインタが進むので、読み込みループの前に1回だけデータの先頭へ移動する
        f.seek(pos)
        if (en.method == 0) {
            while (pos < end) {
                val n = f.read(buf, 0, minOf(buf.size.toLong(), end - pos).toInt())
                if (n <= 0) throw ArchiveError("corrupt")
                out.write(buf, 0, n); crc.update(buf, 0, n); written += n; pos += n
            }
        } else {
            val ob = obuf ?: ByteArray(1 shl 16)
            val inf = Inflater(true)
            try {
                while (pos < end && !inf.finished()) {
                    if (inf.needsInput()) {
                        val n = f.read(buf, 0, minOf(buf.size.toLong(), end - pos).toInt())
                        if (n <= 0) throw ArchiveError("corrupt")
                        inf.setInput(buf, 0, n); pos += n
                    }
                    while (!inf.needsInput() && !inf.finished()) {
                        val m = try { inf.inflate(ob) } catch (ex: DataFormatException) { throw ArchiveError("corrupt") }
                        if (m == 0) break
                        out.write(ob, 0, m); crc.update(ob, 0, m); written += m
                    }
                }
                // 入力を読み切った後に残りが出ることがある
                while (!inf.finished()) {
                    val m = try { inf.inflate(ob) } catch (ex: DataFormatException) { throw ArchiveError("corrupt") }
                    if (m == 0) break
                    out.write(ob, 0, m); crc.update(ob, 0, m); written += m
                }
            } finally { inf.end() }
        }
        if (en.crc != 0L && crc.value != en.crc) throw ArchiveError("corrupt")
        return written
    }

    // ---------- 選別 ----------
    val IMAGE_EXT = setOf("jpg", "jpeg", "jfif", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
    val VIDEO_EXT = setOf("mp4", "m4v", "mov", "webm", "3gp", "3g2", "mkv")

    fun extOf(name: String) = name.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    private val DRIVE_RE = Regex("^[A-Za-z]:")

    /** zip-slip: 絶対パス・ドライブ文字・".." を含むパスは危険とみなす */
    fun isUnsafePath(name: String): Boolean {
        if (name.startsWith("/") || DRIVE_RE.containsMatchIn(name) || name.contains('\u0000')) return true
        return name.split('/').any { it == ".." }
    }

    fun isJunk(name: String): Boolean {
        val parts = name.split('/').filter { it.isNotEmpty() }
        if (parts.any { it == "__MACOSX" || it == ".thumbnails" }) return true
        val base = parts.lastOrNull() ?: return true
        return base == ".DS_Store" || base.startsWith("._") || base.equals("Thumbs.db", true) || base.equals("desktop.ini", true) || base == ".nomedia"
    }

    private fun isBackupManifest(entries: List<Entry>) = entries.any { it.name == "backup.json" }

    class Plan(val media: List<Entry>, val skippedNonMedia: Int, val skippedUnsafe: Int, val skippedJunk: Int, val isBackup: Boolean)

    /** 取り込むメディアを選び、自然順（フォルダのパスを含む）に並べる */
    fun plan(entries: List<Entry>): Plan {
        val media = ArrayList<Entry>()
        var nonMedia = 0; var unsafe = 0; var junk = 0
        for (en in entries) {
            val n = en.name
            if (en.isDirectory) continue
            if (isUnsafePath(n)) { unsafe++; continue }
            if (isJunk(n)) { junk++; continue }
            if (en.usize == 0L && en.csize <= 2L) { junk++; continue }   // 0 バイト
            val ext = extOf(n)
            if (ext in IMAGE_EXT || ext in VIDEO_EXT) media.add(en) else nonMedia++
        }
        media.sortWith { a, b -> naturalCompare(a.name, b.name) }
        return Plan(media, nonMedia, unsafe, junk, isBackupManifest(entries))
    }

    private fun isDigit(c: Char) = c in '0'..'9'

    /** 数字の並びを数値として比べる自然順（大文字小文字は区別しない）。"1.jpg" < "2.jpg" < "10.jpg" */
    fun naturalCompare(a0: String, b0: String): Int {
        val a = a0.lowercase(); val b = b0.lowercase()
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]; val cb = b[j]
            if (isDigit(ca) && isDigit(cb)) {
                var i2 = i; while (i2 < a.length && isDigit(a[i2])) i2++
                var j2 = j; while (j2 < b.length && isDigit(b[j2])) j2++
                val na = a.substring(i, i2).trimStart('0'); val nb = b.substring(j, j2).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb); if (c != 0) return c
                i = i2; j = j2
            } else {
                // フォルダ区切りは他の文字より前（同じフォルダのものをまとめる）
                val va = if (ca == '/') -1 else ca.code
                val vb = if (cb == '/') -1 else cb.code
                if (va != vb) return va - vb
                i++; j++
            }
        }
        val r = (a.length - i) - (b.length - j)
        return if (r != 0) r else a0.compareTo(b0)
    }

    /** アーカイブのファイル名から拡張子を除いたアルバム名 */
    fun albumNameFor(fileName: String): String {
        val base = fileName.substringAfterLast('/').trim()
        val n = if (base.lowercase().endsWith(".zip")) base.dropLast(4) else base.substringBeforeLast('.', base)
        return n.trim().ifBlank { "ZIPのアルバム" }
    }
}
