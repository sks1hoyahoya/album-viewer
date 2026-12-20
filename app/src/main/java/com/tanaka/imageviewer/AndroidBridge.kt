package com.tanaka.imageviewer

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Web(JS) ⇄ ネイティブ。
 * 本体のコピー・サムネ生成・ZIP はすべてネイティブのバックグラウンドスレッドで行い、JS にはメタ情報だけを渡す。
 * 結果は files/pending/<token>.json にも保存し、JS が DB に反映して ackImport するまで残る（再起動しても失われない）。
 */
class AndroidBridge(private val act: MainActivity) {
    val repo = MediaRepo(act)
    private val worker = Executors.newSingleThreadExecutor()
    private val state = PickArchiveState(act)

    /** ピッカー待機中と ZIP 確認待ちの状態を1か所で管理する（完了後の pending JSON は MediaRepo.files/pending/ が管理） */
    private class PickArchiveState(ctx: Context) {
        data class Pick(val token: String, val folderId: String, val kind: String)

        private val prefs = ctx.getSharedPreferences("pick", Context.MODE_PRIVATE)
        private val archiveDir = File(ctx.cacheDir, "archive")
        private val activeTokens = HashSet<String>()
        private val plans = HashMap<String, ArchiveZip.Plan>()   // 選択時に解析した結果（解凍時の再解析を省く。メモリ上だけ）
        private val tokenCharRe = Regex("[^A-Za-z0-9_-]")

        fun archiveFile(token: String) = File(archiveDir, token.replace(tokenCharRe, "_") + ".zip")

        fun savePick(token: String, folderId: String, kind: String) {
            prefs.edit().putString("token", token).putString("folderId", folderId).putString("kind", kind).apply()
        }

        fun consumePick(): Pick? {
            val token = prefs.getString("token", null) ?: return null
            val folderId = prefs.getString("folderId", "") ?: ""
            val kind = prefs.getString("kind", "media") ?: "media"
            prefs.edit().remove("token").remove("folderId").remove("kind").apply()
            return Pick(token, folderId, kind)
        }

        /** 新しい ZIP 選択の開始時に前回の残りをまとめて掃除し、保存先ファイルを返す */
        @Synchronized
        fun prepareArchive(token: String): File {
            archiveDir.mkdirs()
            archiveDir.listFiles()?.forEach { it.delete() }
            plans.clear()
            activeTokens.clear()
            prefs.edit().remove("arc_token").remove("arc_name").apply()
            return archiveFile(token)
        }

        @Synchronized
        fun markArchiveReady(token: String, name: String, plan: ArchiveZip.Plan) {
            plans[token] = plan
            activeTokens.add(token)
            prefs.edit().putString("arc_token", token).putString("arc_name", name).apply()
        }

        @Synchronized
        fun cachedPlan(token: String): ArchiveZip.Plan? = plans[token]

        @Synchronized
        fun finishArchive(token: String) {
            archiveFile(token).delete()
            plans.remove(token)
            activeTokens.remove(token)
        }

        @Synchronized
        fun cancelArchive(token: String) {
            finishArchive(token)
            clearArchiveMeta(token)
        }

        @Synchronized
        fun clearArchiveMeta(token: String) {
            if (prefs.getString("arc_token", null) == token) {
                prefs.edit().remove("arc_token").remove("arc_name").apply()
            }
        }

        @Synchronized
        fun pendingArchiveJson(): String {
            val token = prefs.getString("arc_token", null) ?: return ""
            if (!archiveFile(token).isFile || token in activeTokens) return ""
            return JSONObject().put("token", token).put("name", prefs.getString("arc_name", "") ?: "").toString()
        }
    }

    private fun js(fn: String, vararg args: Any?) {
        val a = args.joinToString(",") { v ->
            when (v) { null -> "null"; is String -> JSONObject.quote(v); is JSONObject, is JSONArray, is Number, is Boolean -> v.toString(); else -> JSONObject.quote(v.toString()) }
        }
        act.evalJs("(function(){try{window.$fn&&window.$fn($a)}catch(e){console.error(e)}})()")
    }

    @JavascriptInterface fun isAndroidApp(): Boolean = true
    @JavascriptInterface fun mediaBase(): String = "/"
    @JavascriptInterface fun setImmersive(on: Boolean) = act.setImmersiveMode(on)

    // ---------- 取り込み ----------
    /** kind: media=フォトピッカー(画像+動画) / mediaDoc=書類UI */
    @JavascriptInterface
    fun pickAndImport(kind: String, token: String, folderId: String): Boolean {
        state.savePick(token, folderId, kind)
        act.launchPicker(kind)
        return true
    }

    @JavascriptInterface
    fun importBackup(token: String): Boolean {
        state.savePick(token, "", "zip")
        act.launchPicker("zip")
        return true
    }

    // ---------- ZIP 解凍（新しいアルバムを作ってそこへ） ----------

    /** 選ばれた ZIP のサイズ（分からなければ -1） */
    private fun uriSize(uri: Uri): Long {
        try {
            act.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
            }
        } catch (_: Exception) {}
        return -1L
    }

    @JavascriptInterface
    fun pickArchive(token: String): Boolean {
        state.savePick(token, "", "archive")
        act.launchPicker("zip")
        return true
    }

    /** アルバム名を決めたら解凍開始。名前確認中にアプリが落ちた場合に備えて ZIP のコピーは解凍まで残す */
    @JavascriptInterface
    fun extractArchive(token: String, albumName: String): Boolean {
        worker.execute {
            val zip = state.archiveFile(token)
            val res = try {
                if (!zip.isFile) throw MediaRepo.Fail("read")
                js("__nativeImportStart", token, -1)
                repo.extractArchive(zip, token, albumName, state.cachedPlan(token)) { d, n -> js("__nativeImportProgress", token, d, n, 0) }
            } catch (e: MediaRepo.Fail) {
                JSONObject().put("token", token).put("kind", "archive").put("error", e.why).put("items", JSONArray()).put("fails", JSONArray())
            } catch (e: Throwable) {
                JSONObject().put("token", token).put("kind", "archive").put("error", "read").put("items", JSONArray()).put("fails", JSONArray())
            } finally {
                state.finishArchive(token)
            }
            repo.writePending(token, res)
            js("__nativeImportDone", res)
        }
        return true
    }

    @JavascriptInterface
    fun cancelArchive(token: String) = state.cancelArchive(token)

    /** 名前確認の途中で画面が作り直されたとき、確認待ちの ZIP があれば返す */
    @JavascriptInterface
    fun pendingArchive(): String = state.pendingArchiveJson()

    private fun onArchivePicked(token: String, uri: Uri) {
        worker.execute {
            val zip = state.prepareArchive(token)
            try {
                // コピー先（キャッシュ）の空き容量を先に確認する
                val size = uriSize(uri)
                if (size > 0 && act.cacheDir.usableSpace < size + 50L * 1024 * 1024) throw MediaRepo.Fail("space")
                (act.contentResolver.openInputStream(uri) ?: throw MediaRepo.Fail("read")).use { i -> zip.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                val entries = java.io.RandomAccessFile(zip, "r").use { ArchiveZip.readEntries(it) }
                val plan = ArchiveZip.plan(entries)
                if (plan.isBackup) throw MediaRepo.Fail("isbackup")
                if (plan.media.isEmpty()) throw MediaRepo.Fail(if (entries.any { it.encrypted }) "password" else "nomedia")
                val name = ArchiveZip.albumNameFor(repo.displayName(uri))
                state.markArchiveReady(token, name, plan)
                js("__nativeArchivePicked", JSONObject().put("token", token).put("name", name).put("count", plan.media.size)
                    .put("videos", plan.media.count { ArchiveZip.extOf(it.name) in ArchiveZip.VIDEO_EXT })
                    .put("skippedNonMedia", plan.skippedNonMedia).put("skippedUnsafe", plan.skippedUnsafe)
                    .put("encrypted", plan.media.count { it.encrypted }))
            } catch (e: Throwable) {
                state.cancelArchive(token)
                val why = when (e) { is MediaRepo.Fail -> e.why; is ArchiveZip.ArchiveError -> e.why; else -> "read" }
                js("__nativeArchivePicked", JSONObject().put("token", token).put("error", why))
            }
        }
    }

    /** ピッカーの結果（Activity から） */
    fun onPicked(uris: List<Uri>) {
        val pick = state.consumePick() ?: return
        val token = pick.token
        val folderId = pick.folderId
        val kind = pick.kind
        if (uris.isEmpty()) { js(if (kind == "archive") "__nativeArchivePicked" else "__nativeImportCancel", if (kind == "archive") JSONObject().put("token", token).put("cancel", true) else token); return }
        if (kind == "archive") { onArchivePicked(token, uris[0]); return }
        worker.execute {
            if (kind == "zip") {
                js("__nativeImportStart", token, 0)
                val res = try {
                    repo.importBackup(uris[0], token) { p -> js("__nativeImportProgress", token, 0, 1, p) }
                } catch (e: MediaRepo.Fail) {
                    JSONObject().put("token", token).put("kind", "backup").put("error", e.why).put("items", JSONArray()).put("fails", JSONArray()).put("folders", JSONArray())
                } catch (e: Throwable) {
                    JSONObject().put("token", token).put("kind", "backup").put("error", "read").put("items", JSONArray()).put("fails", JSONArray()).put("folders", JSONArray())
                }
                repo.writePending(token, res)
                js("__nativeImportDone", res)
                return@execute
            }
            val n = uris.size
            js("__nativeImportStart", token, n)
            val items = JSONArray(); val fails = JSONArray()
            uris.forEachIndexed { i, u ->
                js("__nativeImportProgress", token, i, n, 0)
                try {
                    items.put(repo.importUri(u) { p -> js("__nativeImportProgress", token, i, n, p) })
                } catch (e: Throwable) {
                    val why = (e as? MediaRepo.Fail)?.why ?: "read"
                    fails.put(JSONObject().put("name", u.lastPathSegment?.substringAfterLast('/') ?: "file").put("why", why))
                }
            }
            val res = JSONObject().put("token", token).put("kind", "media").put("folderId", folderId).put("items", items).put("fails", fails)
            repo.writePending(token, res)
            js("__nativeImportDone", res)
        }
    }

    @JavascriptInterface fun listPending(): String = repo.listPending().toString()
    @JavascriptInterface fun ackImport(token: String) {
        repo.ack(token)
        state.clearArchiveMeta(token)
    }

    @JavascriptInterface
    fun deleteMedia(json: String) { try { repo.delete(JSONArray(json)) } catch (_: Exception) {} }

    // ---------- 旧データ移行 ----------
    @JavascriptInterface fun hasMedia(file: String): Boolean = repo.hasMedia(file)
    @JavascriptInterface fun mediaInfo(file: String, mime: String): String =
        try { repo.info(file, mime).toString() } catch (e: Exception) { JSONObject().put("ok", false).toString() }
    @JavascriptInterface fun beginMediaWrite(file: String): Boolean = repo.beginWrite(file)
    @JavascriptInterface fun writeMediaChunk(b64: String): Boolean =
        try { repo.writeChunk(Base64.decode(b64, Base64.DEFAULT)) } catch (_: Exception) { false }
    @JavascriptInterface fun endMediaWrite(mime: String): String =
        try { repo.endWrite(mime).toString() } catch (e: Exception) { JSONObject().put("ok", false).toString() }
    @JavascriptInterface fun abortMediaWrite() = repo.abortWrite()

    // ---------- バックアップ書き出し ----------
    @JavascriptInterface
    fun exportBackup(manifestJson: String, fileName: String): Boolean {
        worker.execute {
            val r = JSONObject()
            try {
                val where = repo.exportBackup(manifestJson, fileName) { p -> js("__nativeExportProgress", p) }
                if (where.startsWith("share:")) {
                    val f = File(where.removePrefix("share:"))
                    val u = FileProvider.getUriForFile(act, act.packageName + ".fileprovider", f)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"; putExtra(Intent.EXTRA_STREAM, u); clipData = ClipData.newRawUri("", u)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    act.runOnUiThread { act.startActivity(Intent.createChooser(send, "バックアップを保存").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                    r.put("ok", true).put("where", "共有先を選んで保存してください")
                } else r.put("ok", true).put("where", where)
            } catch (e: MediaRepo.Fail) {
                r.put("ok", false).put("err", e.why)
            } catch (e: Throwable) {
                r.put("ok", false).put("err", e.javaClass.simpleName)
            }
            js("__nativeExportDone", r)
        }
        return true
    }
}
