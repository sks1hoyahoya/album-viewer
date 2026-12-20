package com.tanaka.imageviewer

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * メディア本体の保存・サムネイル生成・配信（Range 対応）・バックアップ。
 *  files/media/<id>.<ext>   本体（JS には渡さない。WebView へは /media/<file> で配信）
 *  files/thumbs/<id>.jpg    サムネイル（長辺 400px）
 *  files/pending/<token>.json  JS がまだ DB に反映していない取り込み結果（再起動しても失われない）
 */
class MediaRepo(private val ctx: Context) {
    class Fail(val why: String) : Exception(why)

    val mediaDir = File(ctx.filesDir, "media").apply { mkdirs() }
    val thumbDir = File(ctx.filesDir, "thumbs").apply { mkdirs() }
    private val pendingDir = File(ctx.filesDir, "pending").apply { mkdirs() }
    private val rnd = SecureRandom()
    private val nameRe = Regex("^[A-Za-z0-9_-]{1,80}\\.[A-Za-z0-9]{1,5}$")
    private val idRe = Regex("^[A-Za-z0-9_-]{1,80}$")
    private val heicBrandRe = Regex("heic|heix|hevc|hevx|heim|heis|mif1|msf1")
    private val serveRe = Regex("^/(media|thumbs)/([^/]+)$")
    private val unsafeNameRe = Regex("[\\\\/:*?\"<>|]")
    private val extRe = Regex("^[a-z0-9]{1,5}$")

    companion object {
        const val THUMB = 400
        fun mimeForExt(ext: String): String = when (ext.lowercase()) {
            "jpg", "jpeg", "jfif" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"
            "bmp" -> "image/bmp"; "heic" -> "image/heic"; "heif" -> "image/heif"; "avif" -> "image/avif"
            "mp4", "m4v" -> "video/mp4"; "mov" -> "video/quicktime"; "webm" -> "video/webm"
            "3gp" -> "video/3gpp"; "3g2" -> "video/3gpp2"; "mkv" -> "video/x-matroska"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase()) ?: "application/octet-stream"
        }
    }

    fun newId(): String = "m" + System.currentTimeMillis().toString(36) + (1..6).map { "abcdefghijklmnopqrstuvwxyz0123456789"[rnd.nextInt(36)] }.joinToString("")

    fun validName(n: String) = nameRe.matches(n)

    // ---------- 先頭バイトでの種類判定 ----------
    private fun sniff(f: File): Pair<String, String>? {   // (mime, ext)
        val h = ByteArray(32)
        val n = try { f.inputStream().use { it.read(h) } } catch (_: Exception) { -1 }
        if (n < 12) return null
        val s = String(h, 0, n, Charsets.ISO_8859_1)
        if (h[0] == 0xFF.toByte() && h[1] == 0xD8.toByte()) return "image/jpeg" to "jpg"
        if (s.startsWith("\u0089PNG")) return "image/png" to "png"
        if (s.startsWith("GIF8")) return "image/gif" to "gif"
        if (s.startsWith("RIFF") && s.substring(8, 12) == "WEBP") return "image/webp" to "webp"
        if (s.startsWith("BM")) return "image/bmp" to "bmp"
        if (h[0] == 0x1A.toByte() && h[1] == 0x45.toByte() && h[2] == 0xDF.toByte() && h[3] == 0xA3.toByte()) return "video/webm" to "webm"
        if (s.substring(4, 8) == "ftyp") {
            val b = s.substring(8, 12)
            if (b.matches(heicBrandRe)) return "image/heic" to "heic"
            if (b == "avif" || b == "avis") return "image/avif" to "avif"
            if (b.startsWith("qt")) return "video/quicktime" to "mov"
            if (b.startsWith("3g")) return "video/3gpp" to "3gp"
            return "video/mp4" to "mp4"
        }
        return null
    }

    private fun copy(input: InputStream, out: OutputStream, total: Long, onProg: (Double) -> Unit) {
        val buf = ByteArray(1 shl 16)
        var done = 0L
        var last = 0L
        while (true) {
            val n = input.read(buf); if (n < 0) break
            out.write(buf, 0, n); done += n
            val now = System.currentTimeMillis()
            if (total > 0 && now - last > 200) { last = now; onProg(min(1.0, done.toDouble() / total)) }
        }
    }

    // ---------- 取り込み（URI → ファイル + サムネ） ----------
    fun importUri(uri: Uri, onProg: (Double) -> Unit): JSONObject {
        val cr = ctx.contentResolver
        var name = ""; var size = -1L; var taken = 0L
        try {
            cr.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).let { if (it >= 0) name = c.getString(it) ?: "" }
                    c.getColumnIndex(OpenableColumns.SIZE).let { if (it >= 0 && !c.isNull(it)) size = c.getLong(it) }
                    c.getColumnIndex("datetaken").let { if (it >= 0 && !c.isNull(it)) taken = c.getLong(it) }
                    if (taken == 0L) c.getColumnIndex("last_modified").let { if (it >= 0 && !c.isNull(it)) taken = c.getLong(it) }
                    if (taken == 0L) c.getColumnIndex("date_modified").let { if (it >= 0 && !c.isNull(it)) taken = c.getLong(it) * 1000 }
                }
            }
        } catch (_: Exception) {}
        if (name.isBlank()) name = uri.lastPathSegment?.substringAfterLast('/') ?: "media"
        if (size > 0 && ctx.filesDir.usableSpace < size + 50L * 1024 * 1024) throw Fail("space")
        var mime = try { cr.getType(uri) } catch (_: Exception) { null } ?: ""
        var ext = name.substringAfterLast('.', "").lowercase()
        val id = newId()
        val part = File(mediaDir, "$id.part")
        try {
            (cr.openInputStream(uri) ?: throw Fail("read")).use { i -> part.outputStream().use { o -> copy(i, o, size, onProg) } }
        } catch (e: Fail) { part.delete(); throw e } catch (e: Exception) { part.delete(); throw Fail("read") }
        if (part.length() == 0L) { part.delete(); throw Fail("empty") }
        val sn = sniff(part)
        if (sn != null && (mime.isBlank() || mime == "application/octet-stream" || !(mime.startsWith("image/") || mime.startsWith("video/")))) { mime = sn.first }
        if (mime.isBlank() || mime == "application/octet-stream") mime = mimeForExt(ext)
        val isVideo = mime.startsWith("video/") || (sn?.first?.startsWith("video/") == true && !mime.startsWith("image/"))
        val isImage = !isVideo && (mime.startsWith("image/") || ext in ArchiveZip.IMAGE_EXT)
        if (!isVideo && !isImage) { part.delete(); throw Fail("notmedia") }
        if (ext.isBlank() || !(ext in ArchiveZip.VIDEO_EXT || ext in ArchiveZip.IMAGE_EXT)) ext = sn?.second ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: if (isVideo) "mp4" else "jpg"
        return finishImportOrClean(id, part, name, mime, ext, isVideo, taken)
    }

    /** finishImport を実行し、失敗したら途中ファイル（part・本体・サムネ）を掃除して Fail に揃える */
    private fun finishImportOrClean(id: String, part: File, name: String, mime: String, ext: String, isVideo: Boolean, taken: Long): JSONObject {
        return try {
            finishImport(id, part, name, mime, ext, isVideo, taken)
        } catch (e: Exception) {
            part.delete(); File(thumbDir, "$id.jpg").delete()
            mediaDir.listFiles { x -> x.name.startsWith("$id.") }?.forEach { x -> x.delete() }
            throw if (e is Fail) e else Fail(if (isVideo) "video" else "decode")
        }
    }

    /** part ファイルを本体として確定し、サムネとメタ情報を作る */
    private fun finishImport(id: String, part: File, name0: String, mime0: String, ext0: String, isVideo: Boolean, taken: Long): JSONObject {
        var name = name0; var mime = mime0; var ext = ext0
        val heic = !isVideo && (mime == "image/heic" || mime == "image/heif" || ext == "heic" || ext == "heif")
        val file: File
        if (heic) {
            // HEIC/HEIF は WebView で表示できない端末が多いので、取り込み時に JPEG へ変換して保存（Android 9+）
            if (Build.VERSION.SDK_INT < 28) throw Fail("heic")
            val bmp = try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(part)) { d, _, _ -> d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE }
            } catch (e: Throwable) { throw Fail("heic") }
            file = File(mediaDir, "$id.jpg")
            val tmp = File(mediaDir, "$id.jpgtmp")
            val flat = flattened(bmp)
            try { tmp.outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
            finally { if (flat !== bmp) flat.recycle() }
            bmp.recycle(); part.delete()
            if (!tmp.renameTo(file)) throw Fail("read")
            name = name.substringBeforeLast('.', name) + ".jpg"; mime = "image/jpeg"; ext = "jpg"
        } else {
            file = File(mediaDir, "$id.$ext")
            if (!part.renameTo(file)) throw Fail("read")
        }
        val info = makeThumb(id, file, isVideo)
        return JSONObject().put("id", id).put("kind", if (isVideo) "video" else "image").put("name", name)
            .put("mime", mime).put("file", file.name).put("size", file.length())
            .put("w", info[0]).put("h", info[1]).put("duration", info[2])
            .put("taken", if (taken > 0) taken else System.currentTimeMillis()).put("added", System.currentTimeMillis())
    }

    // ---------- サムネイル ----------
    private fun flattened(b: Bitmap): Bitmap {
        if (!b.hasAlpha()) return b
        val o = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.RGB_565)
        Canvas(o).apply { drawColor(Color.parseColor("#222733")); drawBitmap(b, 0f, 0f, null) }
        return o
    }

    private fun saveThumb(id: String, b: Bitmap) {
        val out = File(thumbDir, "$id.jpg"); val tmp = File(thumbDir, "$id.tmp")
        val flat = flattened(b)
        try { tmp.outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 80, it) } }
        finally { if (flat !== b) flat.recycle() }
        tmp.renameTo(out)
    }

    private fun placeholder(id: String) {
        val b = Bitmap.createBitmap(160, 160, Bitmap.Config.RGB_565); b.eraseColor(Color.parseColor("#222733")); saveThumb(id, b); b.recycle()
    }

    /** @return [width, height, durationMs]（向き補正済み） */
    fun makeThumb(id: String, f: File, isVideo: Boolean): LongArray = if (isVideo) videoThumb(id, f) else imageThumb(id, f)

    private fun imageThumb(id: String, f: File): LongArray {
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                var ow = 0; var oh = 0
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, info, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    ow = info.size.width; oh = info.size.height
                    val s = min(1f, THUMB.toFloat() / max(ow, oh))
                    d.setTargetSize(max(1, (ow * s).roundToInt()), max(1, (oh * s).roundToInt()))
                }
                if (ow != oh && (bmp.width > bmp.height) != (ow > oh)) { val t = ow; ow = oh; oh = t }  // EXIF 回転
                saveThumb(id, bmp); bmp.recycle()
                return longArrayOf(ow.toLong(), oh.toLong(), 0)
            } catch (_: Throwable) { /* BitmapFactory へ */ }
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) throw Fail("decode")
        var ss = 1
        while (max(o.outWidth, o.outHeight) / (ss * 2) >= THUMB) ss *= 2
        var b = BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = ss }) ?: throw Fail("decode")
        val rot = try { ExifInterface(f.absolutePath).rotationDegrees } catch (_: Exception) { 0 }
        val s = min(1f, THUMB.toFloat() / max(b.width, b.height))
        val m = Matrix().apply { postScale(s, s); if (rot != 0) postRotate(rot.toFloat()) }
        val t = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
        if (t != b) b.recycle(); b = t
        saveThumb(id, b); b.recycle()
        var w = o.outWidth.toLong(); var h = o.outHeight.toLong()
        if (rot == 90 || rot == 270) { val x = w; w = h; h = x }
        return longArrayOf(w, h, 0)
    }

    private fun videoThumb(id: String, f: File): LongArray {
        val r = MediaMetadataRetriever()
        try {
            try { r.setDataSource(f.absolutePath) } catch (e: Exception) { throw Fail("video") }
            if (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes") throw Fail("video")
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toLongOrNull() ?: 0L
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toLongOrNull() ?: 0L
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val x = w; w = h; h = x }
            val t = min(1_000_000L, dur * 1000 / 3)
            var frame: Bitmap? = try {
                if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB, THUMB)
                else r.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (_: Throwable) { null }
            if (frame == null) frame = try { r.frameAtTime } catch (_: Throwable) { null }
            if (frame != null) {
                val s = min(1f, THUMB.toFloat() / max(frame.width, frame.height))
                val sc = if (s < 1f) Bitmap.createScaledBitmap(frame, max(1, (frame.width * s).roundToInt()), max(1, (frame.height * s).roundToInt()), true) else frame
                saveThumb(id, sc); if (sc != frame) sc.recycle(); frame.recycle()
            } else placeholder(id)
            return longArrayOf(w, h, dur)
        } finally { try { r.release() } catch (_: Exception) {} }
    }

    // ---------- 移行（旧 IndexedDB の本体を JS から受け取る） ----------
    private var wOut: OutputStream? = null
    private var wFile: String? = null

    @Synchronized fun beginWrite(file: String): Boolean {
        abortWrite()
        if (!validName(file)) return false
        wFile = file; wOut = File(mediaDir, "$file.part").outputStream().buffered(1 shl 16)
        return true
    }
    @Synchronized fun writeChunk(bytes: ByteArray): Boolean = try { wOut!!.write(bytes); true } catch (_: Exception) { false }
    @Synchronized fun endWrite(mime: String): JSONObject {
        val file = wFile ?: return JSONObject().put("ok", false)
        return try {
            wOut?.close(); wOut = null; wFile = null
            val part = File(mediaDir, "$file.part"); val dst = File(mediaDir, file)
            if (!part.renameTo(dst)) throw Fail("read")
            info(file, mime)
        } catch (e: Exception) { abortWrite(); JSONObject().put("ok", false).put("err", e.message ?: "") }
    }
    @Synchronized fun abortWrite() {
        try { wOut?.close() } catch (_: Exception) {}
        wFile?.let { File(mediaDir, "$it.part").delete() }
        wOut = null; wFile = null
    }
    fun hasMedia(file: String) = validName(file) && File(mediaDir, file).isFile

    /** 既存ファイルの情報（サムネが無ければ作る） */
    fun info(file: String, mime: String): JSONObject {
        if (!validName(file)) return JSONObject().put("ok", false)
        val f = File(mediaDir, file)
        if (!f.isFile) return JSONObject().put("ok", false)
        val id = file.substringBeforeLast('.')
        val ext = file.substringAfterLast('.').lowercase()
        val isVideo = mime.startsWith("video/") || ext in ArchiveZip.VIDEO_EXT
        val i = makeThumb(id, f, isVideo)
        return JSONObject().put("ok", true).put("w", i[0]).put("h", i[1]).put("duration", i[2]).put("size", f.length())
            .put("kind", if (isVideo) "video" else "image")
    }

    fun delete(items: JSONArray) {
        for (k in 0 until items.length()) {
            val o = items.optJSONObject(k) ?: continue
            val file = o.optString("file"); val id = o.optString("id")
            if (validName(file)) File(mediaDir, file).delete()
            if (id.matches(idRe)) File(thumbDir, "$id.jpg").delete()
        }
    }

    // ---------- 未反映の取り込み結果 ----------
    fun writePending(token: String, res: JSONObject) {
        val f = File(pendingDir, "$token.json"); val t = File(pendingDir, "$token.tmp")
        t.writeText(res.toString()); t.renameTo(f)
    }
    fun listPending(): JSONArray {
        val a = JSONArray()
        pendingDir.listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.lastModified() }?.forEach {
            try { a.put(JSONObject(it.readText())) } catch (_: Exception) { it.delete() }
        }
        return a
    }
    fun ack(token: String) { if (token.matches(idRe)) File(pendingDir, "$token.json").delete() }

    // ---------- WebView への配信（Range 対応） ----------
    fun serve(path: String, headers: Map<String, String>?): WebResourceResponse {
        val m = serveRe.find(path)
        val name = m?.groupValues?.get(2)?.let { Uri.decode(it) }
        if (m == null || name == null || !validName(name)) return status(404, "Not Found")
        val f = File(if (m.groupValues[1] == "media") mediaDir else thumbDir, name)
        if (!f.isFile) return status(404, "Not Found")
        val len = f.length()
        val mime = mimeForExt(name.substringAfterLast('.'))
        val range = headers?.entries?.firstOrNull { it.key.equals("Range", true) }?.value
        val h = hashMapOf("Accept-Ranges" to "bytes", "Cache-Control" to "max-age=31536000", "Access-Control-Allow-Origin" to "*")
        return when (val r = RangeUtil.parse(range, len)) {
            is RangeUtil.Result.Full -> {
                h["Content-Length"] = len.toString()
                WebResourceResponse(mime, null, 200, "OK", h, FileInputStream(f))
            }
            is RangeUtil.Result.Partial -> {
                h["Content-Range"] = "bytes ${r.start}-${r.end}/$len"; h["Content-Length"] = r.length.toString()
                WebResourceResponse(mime, null, 206, "Partial Content", h, RangeUtil.openSlice(f, r.start, r.length))
            }
            is RangeUtil.Result.Unsatisfiable -> {
                h["Content-Range"] = "bytes */$len"
                WebResourceResponse(mime, null, 416, "Range Not Satisfiable", h, ByteArrayInputStream(ByteArray(0)))
            }
        }
    }
    private fun status(code: Int, msg: String) = WebResourceResponse("text/plain", "utf-8", code, msg, emptyMap(), ByteArrayInputStream(ByteArray(0)))

    // ---------- バックアップ ----------
    /** 「ダウンロード」へ保存（Android 10+）。9 以前は cache に書いて共有シート */
    class Dest(val out: OutputStream, val finish: () -> String, val abort: () -> Unit)

    fun openDownload(name: String, mime: String): Dest {
        val safe = name.replace(unsafeNameRe, "_")
        if (Build.VERSION.SDK_INT >= 29) {
            val cr = ctx.contentResolver
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safe); put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS); put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw Fail("write")
            val out = cr.openOutputStream(uri) ?: throw Fail("write")
            return Dest(out, {
                cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                var n = safe
                cr.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) n = it.getString(0) }
                "ダウンロード/$n"
            }, { try { cr.delete(uri, null, null) } catch (_: Exception) {} })
        }
        val dir = File(ctx.cacheDir, "shared").apply { deleteRecursively(); mkdirs() }
        val f = File(dir, safe)
        return Dest(f.outputStream(), { "share:" + f.absolutePath }, { f.delete() })
    }

    /** manifest: Web 側の backup.json（images[].src = files/media 内のファイル名） */
    fun exportBackup(manifestJson: String, fileName: String, onProg: (Double) -> Unit): String {
        val man = JSONObject(manifestJson)
        val imgs = man.optJSONArray("images") ?: JSONArray()
        val keep = JSONArray()
        val files = ArrayList<Pair<String, File>>()
        for (k in 0 until imgs.length()) {
            val o = imgs.getJSONObject(k)
            val src = o.optString("src")
            val f = File(mediaDir, src)
            if (!validName(src) || !f.isFile) continue
            o.remove("src"); o.put("file", "images/$src")
            keep.put(o); files.add("images/$src" to f)
        }
        man.put("images", keep)
        val total = files.sumOf { it.second.length() }
        if (Build.VERSION.SDK_INT < 29 && ctx.cacheDir.usableSpace < total + 20L * 1024 * 1024) throw Fail("space")
        val d = openDownload(fileName, "application/zip")
        try {
            var last = 0L
            d.out.use { BackupZip.write(it, man.toString().toByteArray(), files) { done, all ->
                val now = System.currentTimeMillis(); if (now - last > 250) { last = now; onProg(done.toDouble() / max(1L, all)) } } }
            return d.finish()
        } catch (e: Exception) { d.abort(); throw e }
    }

    /** バックアップ ZIP をストリームで読み、本体をファイルへ。結果は pending 形式の JSON */
    fun importBackup(uri: Uri, token: String, onProg: (Double) -> Unit): JSONObject {
        val cr = ctx.contentResolver
        var total = -1L
        try { cr.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) total = it.getLong(0) } } catch (_: Exception) {}
        if (total > 0 && ctx.filesDir.usableSpace < total + 50L * 1024 * 1024) throw Fail("space")
        var manifest: String? = null
        val copied = LinkedHashMap<String, File>()
        var read = 0L; var last = 0L
        val raw = cr.openInputStream(uri) ?: throw Fail("read")
        val counting = object : FilterInputStream(raw) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n > 0) { read += n; val now = System.currentTimeMillis(); if (total > 0 && now - last > 250) { last = now; onProg(min(1.0, read.toDouble() / total)) } }
                return n
            }
        }
        try {
            counting.use { s ->
                BackupZip.read(s) { name, data ->
                    if (name == "backup.json") manifest = data.readBytes().toString(Charsets.UTF_8)
                    else if (name.startsWith("images/")) {
                        var ext = name.substringAfterLast('.', "").lowercase()
                        if (!ext.matches(extRe)) ext = "bin"
                        val id = newId()
                        val part = File(mediaDir, "$id.part")
                        part.outputStream().use { o -> data.copyTo(o, 1 shl 16) }
                        val dst = File(mediaDir, "$id.$ext")
                        part.renameTo(dst); copied[name] = dst
                    }
                }
            }
        } catch (e: Exception) {
            copied.values.forEach { it.delete() }
            throw Fail(if (e is java.util.zip.ZipException) "notbackup" else "read")
        }
        val man = try { JSONObject(manifest ?: throw Fail("notbackup")) } catch (e: Exception) { copied.values.forEach { it.delete() }; throw Fail("notbackup") }
        if (man.optString("app") != "album-viewer") { copied.values.forEach { it.delete() }; throw Fail("notbackup") }
        val items = JSONArray(); val fails = JSONArray()
        val imgs = man.optJSONArray("images") ?: JSONArray()
        for (k in 0 until imgs.length()) {
            val o = imgs.getJSONObject(k)
            val nm = o.optString("name", "media")
            val f = copied.remove(o.optString("file"))
            if (f == null) { fails.put(JSONObject().put("name", nm).put("why", "read")); continue }
            val ext = f.name.substringAfterLast('.')
            val mime = o.optString("type").ifBlank { mimeForExt(ext) }
            val isVideo = o.optString("kind") == "video" || mime.startsWith("video/") || ext in ArchiveZip.VIDEO_EXT
            val id = f.name.substringBeforeLast('.')
            try {
                val i = makeThumb(id, f, isVideo)
                items.put(JSONObject().put("id", id).put("kind", if (isVideo) "video" else "image").put("name", nm).put("mime", mime)
                    .put("file", f.name).put("size", f.length()).put("w", i[0]).put("h", i[1]).put("duration", i[2])
                    .put("taken", o.optLong("taken", System.currentTimeMillis())).put("added", o.optLong("added", System.currentTimeMillis()))
                    .put("folderId", o.optString("folderId")).put("order", o.optDouble("order", k.toDouble())))
            } catch (e: Exception) {
                f.delete(); File(thumbDir, "$id.jpg").delete()
                fails.put(JSONObject().put("name", nm).put("why", if (isVideo) "video" else "decode"))
            }
        }
        copied.values.forEach { it.delete() }
        return JSONObject().put("token", token).put("kind", "backup").put("folders", man.optJSONArray("folders") ?: JSONArray())
            .put("items", items).put("fails", fails)
    }

    // ---------- ZIP 解凍（一般の ZIP から新しいアルバムへ） ----------
    /** 選ばれた ZIP の表示名 */
    fun displayName(uri: Uri): String {
        var name = ""
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: ""
            }
        } catch (_: Exception) {}
        if (name.isBlank()) name = uri.lastPathSegment?.substringAfterLast('/') ?: ""
        return name
    }

    /**
     * ZIP 内の画像・動画を files/media へ1件ずつ展開し、サムネを作る。
     * onProg(done, total)。戻り値は取り込み結果（kind=archive）。アルバムの作成は JS 側で行う。
     */
    fun extractArchive(zip: File, token: String, albumName: String, cachedPlan: ArchiveZip.Plan? = null, onProg: (Int, Int) -> Unit): JSONObject {
        val items = JSONArray(); val fails = JSONArray()
        val raf = try { java.io.RandomAccessFile(zip, "r") } catch (e: Exception) { throw Fail("read") }
        raf.use { f ->
            // 選択時に解析済みの一覧があればそれを使い、なければ（再起動後など）読み直す
            val plan = cachedPlan ?: run {
                val entries = try { ArchiveZip.readEntries(f) } catch (e: ArchiveZip.ArchiveError) { throw Fail(e.why) } catch (e: Exception) { throw Fail("corrupt") }
                ArchiveZip.plan(entries)
            }
            if (plan.isBackup) throw Fail("isbackup")
            val total = plan.media.size
            var encrypted = 0
            val buf = ByteArray(1 shl 16); val obuf = ByteArray(1 shl 16)   // 展開用バッファは使い回す
            plan.media.forEachIndexed { i, en ->
                onProg(i, total)
                val path = en.name
                val base = path.substringAfterLast('/')
                if (en.encrypted) { encrypted++; fails.put(JSONObject().put("name", path).put("why", "password")); return@forEachIndexed }
                if (ctx.filesDir.usableSpace < en.usize + 50L * 1024 * 1024) { fails.put(JSONObject().put("name", path).put("why", "space")); return@forEachIndexed }
                val id = newId()
                val part = File(mediaDir, "$id.part")
                try {
                    part.outputStream().buffered(1 shl 16).use { o -> ArchiveZip.extract(f, en, o, buf, obuf) }
                    if (part.length() == 0L) throw Fail("empty")
                    val sn = sniff(part)
                    val ext = ArchiveZip.extOf(base)
                    val isVideo = ext in ArchiveZip.VIDEO_EXT || (sn?.first?.startsWith("video/") == true)
                    val mime = if (sn != null && (sn.first.startsWith("video/") == isVideo)) sn.first else mimeForExt(ext)
                    val o = finishImportOrClean(id, part, base, mime, ext, isVideo, en.time)
                    // 表示名は ZIP 内のパス（フォルダがあれば含める）にして、どのファイルか分かるようにする
                    val nm = o.getString("name")
                    if (path.contains('/')) o.put("name", path.substringBeforeLast('/') + "/" + nm)
                    items.put(o)
                } catch (e: Throwable) {
                    part.delete()
                    val why = when (e) {
                        is Fail -> e.why
                        is ArchiveZip.ArchiveError -> if (e.why == "password" || e.why == "unsupported") e.why else "corrupt"
                        else -> "read"
                    }
                    if (why == "password") encrypted++
                    fails.put(JSONObject().put("name", path).put("why", why))
                }
            }
            onProg(total, total)
            // 全部パスワード付きなら、アルバムを作らずエラーとして返す
            if (total > 0 && encrypted == total) throw Fail("password")
            if (total == 0) throw Fail("nomedia")
            return JSONObject().put("token", token).put("kind", "archive").put("albumName", albumName)
                .put("items", items).put("fails", fails)
                .put("skippedNonMedia", plan.skippedNonMedia).put("skippedUnsafe", plan.skippedUnsafe).put("skippedJunk", plan.skippedJunk)
        }
    }
}
