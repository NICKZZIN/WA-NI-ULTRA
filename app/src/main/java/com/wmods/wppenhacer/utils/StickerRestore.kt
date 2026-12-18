package com.wmods.wppenhacer.utils

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import android.util.Base64
import android.util.Xml
import com.topjohnwu.superuser.Shell
import com.wmods.wppenhacer.xposed.core.FeatureLoader
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object StickerRestore {

    private val PACKAGES = listOf(FeatureLoader.PACKAGE_WPP, FeatureLoader.PACKAGE_BUSINESS)
    private const val DB_RELATIVE_PATH = "databases/stickers.db"
    private const val MSGSTORE_RELATIVE_PATH = "databases/msgstore.db"
    private const val STICKERS_RELATIVE_PATH = "files/Stickers"
    private const val SOUNDS_RELATIVE_PATH = "files/Stickers/sounds"
    private const val ACTIVE_ACCOUNT_PATH = "app_account_switching/active_account"
    private const val MIME_WEBP = "image/webp"
    private const val MIME_LOTTIE = "application/was"
    private const val DEFAULT_SIZE = 512

    private const val SELECT_DEFAULTS = "SELECT plain_file_hash FROM stickers"
    private const val SELECT_STARRED = "SELECT plaintext_hash FROM starred_stickers"
    private const val SELECT_MEDIA =
        "SELECT file_hash, enc_file_hash, media_key, direct_path, mime_type, width, height " +
                "FROM message_media WHERE file_hash IS NOT NULL AND media_key IS NOT NULL " +
                "AND direct_path IS NOT NULL"

    data class StickerTarget(
        val packageName: String,
        val userId: Int,
        val dir: String,
        val accountId: String?,
        val name: String?,
        val phone: String?,
        val isActive: Boolean
    ) {
        val dbPath: String get() = "$dir/$DB_RELATIVE_PATH"
        val msgstorePath: String get() = "$dir/$MSGSTORE_RELATIVE_PATH"
        val stickersPath: String get() = "$dir/$STICKERS_RELATIVE_PATH"
        val soundsPath: String get() = "$dir/$SOUNDS_RELATIVE_PATH"
    }

    data class Preview(val total: Int, val starred: Int, val toRestore: Int)

    data class BackupResult(
        val ok: Boolean,
        val zipFile: File?,
        val stickerCount: Int,
        val soundCount: Int,
        val message: String
    )

    data class RestoreZipResult(
        val ok: Boolean,
        val restoredFiles: Int,
        val restoredSounds: Int,
        val indexedStarred: Int,
        val message: String
    )

    val isRootAvailable: Boolean get() = rootShell() != null

    fun findTargets(): List<StickerTarget> {
        val dataDirs = PACKAGES.joinToString(" ") { "/data/user/*/$it" }
        val command =
            "for d in $dataDirs; do [ -d \"\$d\" ] || continue; " +
                    "for f in \"\$d\"/$DB_RELATIVE_PATH \"\$d\"/accounts/*/$DB_RELATIVE_PATH; do " +
                    "[ -f \"\$f\" ] && echo \"\$f\"; done; done"
        val output = exec(command).output ?: return emptyList()
        val activeAccounts = HashMap<String, String?>()
        return output.lines()
            .map { it.trim() }
            .filter { it.endsWith(DB_RELATIVE_PATH) }
            .mapNotNull { path -> parseTarget(path, activeAccounts) }
            .sortedWith(compareBy({ it.packageName }, { it.userId }, { !it.isActive }, { it.accountId }))
    }

    private fun parseTarget(path: String, activeAccounts: MutableMap<String, String?>): StickerTarget? {
        val dir = path.removeSuffix("/$DB_RELATIVE_PATH")
        val segments = dir.removePrefix("/data/user/").split("/")
        val userId = segments.getOrNull(0)?.toIntOrNull() ?: return null
        val packageName = segments.getOrNull(1)?.takeIf { it in PACKAGES } ?: return null
        val accountId = if (segments.getOrNull(2) == "accounts") segments.getOrNull(3) else null
        val baseDir = "/data/user/$userId/$packageName"
        val activeAccount = activeAccounts.getOrPut(baseDir) {
            exec("cat ${quote("$baseDir/$ACTIVE_ACCOUNT_PATH")}").output
                ?.trim()?.ifEmpty { null }
        }
        val prefs = readAccountPrefs(dir, packageName)
        return StickerTarget(
            packageName = packageName,
            userId = userId,
            dir = dir,
            accountId = accountId,
            name = prefs["push_name"]?.ifBlank { null },
            phone = resolvePhone(prefs),
            isActive = if (activeAccount == null) accountId == null else accountId == activeAccount
        )
    }

    private fun readAccountPrefs(dir: String, packageName: String): Map<String, String> {
        val values = HashMap<String, String>()
        readPrefs("$dir/shared_prefs/startup_prefs.xml", setOf("push_name"), values)
        readPrefs(
            "$dir/shared_prefs/${packageName}_preferences_light.xml",
            setOf("registration_jid", "cc", "ph"),
            values
        )
        return values
    }

    private fun readPrefs(file: String, keys: Set<String>, into: MutableMap<String, String>) {
        val xml = exec("cat ${quote(file)}").output ?: return
        runCatching {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xml))
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG || parser.name != "string") continue
                val key = parser.getAttributeValue(null, "name") ?: continue
                if (key in keys) into[key] = parser.nextText()
            }
        }
    }

    private fun resolvePhone(prefs: Map<String, String>): String? {
        prefs["registration_jid"]?.substringBefore("@")?.takeIf { it.isNotBlank() }
            ?.let { return "+$it" }
        val cc = prefs["cc"].orEmpty()
        val ph = prefs["ph"].orEmpty()
        return if (cc.isNotBlank() && ph.isNotBlank()) "+$cc $ph" else null
    }

    private class StickerFile(
        val hash: String,
        val isLottie: Boolean,
        val size: Long,
        val modifiedMs: Long,
        val width: Int,
        val height: Int
    )

    private class MediaInfo(
        val encHash: String?,
        val mediaKey: String,
        val directPath: String,
        val mimeType: String?,
        val width: Int,
        val height: Int
    )

    private fun getTableColumns(db: SQLiteDatabase, table: String): Set<String> {
        val cols = LinkedHashSet<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0) {
                    cursor.getString(nameIdx)?.let(cols::add)
                }
            }
        }
        return cols
    }

    private fun buildDynamicInsertStarredSql(availableCols: Set<String>): Pair<String, List<String>> {
        val desiredCols = listOf(
            "plaintext_hash",
            "timestamp",
            "url",
            "enc_hash",
            "direct_path",
            "mimetype",
            "media_key",
            "file_size",
            "width",
            "height",
            "is_first_party",
            "is_avatar",
            "is_fun_sticker",
            "is_lottie",
            "premium"
        )
        val activeCols = desiredCols.filter { it in availableCols }
        val placeholders = activeCols.joinToString(", ") { "?" }
        val sql = "INSERT OR IGNORE INTO starred_stickers (${activeCols.joinToString(", ")}) VALUES ($placeholders)"
        return sql to activeCols
    }

    fun preview(context: Context, target: StickerTarget): Preview {
        val files = listStickerFiles(target)
        val db = copyToCache(context, target.dbPath, "stickers.db")
        return openDatabase(db).use { database ->
            val defaults = runCatching { database.hashes(SELECT_DEFAULTS) }.getOrDefault(emptySet())
            val starred = runCatching { database.hashes(SELECT_STARRED) }.getOrDefault(emptySet())
            val candidates = files.filterNot { it.hash in defaults }
            val alreadyStarred = candidates.count { it.hash in starred }
            Preview(candidates.size, alreadyStarred, candidates.size - alreadyStarred)
        }.also { clearCache(context) }
    }

    fun restore(context: Context, target: StickerTarget): Int {
        runRoot("am force-stop --user ${target.userId} ${target.packageName}")
        val files = listStickerFiles(target)
        val db = copyToCache(context, target.dbPath, "stickers.db")
        val restored = openDatabase(db).use { database ->
            val skip = runCatching { database.hashes(SELECT_DEFAULTS) }.getOrDefault(emptySet()) +
                runCatching { database.hashes(SELECT_STARRED) }.getOrDefault(emptySet())
            val pending = files.filterNot { it.hash in skip }
            if (pending.isEmpty()) return@use 0
            val media = readMediaInfo(context, target, pending.mapTo(HashSet()) { it.hash })
            val tableCols = getTableColumns(database, "starred_stickers")
            if ("plaintext_hash" !in tableCols) {
                throw IllegalStateException("Tabela starred_stickers não encontrada ou incompatível.")
            }
            val (insertSql, activeCols) = buildDynamicInsertStarredSql(tableCols)
            database.beginTransaction()
            val count = try {
                database.compileStatement(insertSql).use { statement ->
                    pending.sumOf { file -> insertDynamic(statement, activeCols, file, media[file.hash]) }
                }.also { database.setTransactionSuccessful() }
            } finally {
                database.endTransaction()
            }
            database.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            database.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
            count
        }
        if (restored > 0) {
            pushDbBackToWhatsApp(target, db)
        }
        clearCache(context)
        return restored
    }

    /**
     * Creates a complete ZIP backup of ALL stickers (`.webp`, `.was`), ALL sound-sticker audio
     * files (`files/Stickers/sounds/*.opus` / `.ogg`), and a clean snapshot of `stickers.db`.
     */
    fun backupAllStickersToZip(
        context: Context,
        target: StickerTarget,
        outDir: File
    ): BackupResult {
        if (!isRootAvailable) {
            return BackupResult(false, null, 0, 0, "Acesso Root necessário para fazer backup das figurinhas.")
        }
        val stageRoot = File(context.cacheDir, "sticker_backup_stage_${System.currentTimeMillis()}").apply { mkdirs() }
        return try {
            outDir.mkdirs()
            val stageStickers = File(stageRoot, "stickers").apply { mkdirs() }
            val stageSounds = File(stageRoot, "sounds").apply { mkdirs() }
            val dbCopy = copyToCache(context, target.dbPath, "stickers.db")
            // Checkpoint WAL cleanly into the single db file before archiving
            runCatching {
                openDatabase(dbCopy).use { database ->
                    database.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                    database.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
                }
            }

            // Copy all sticker files and sound files into app-readable staging dir via root
            val copyCmd = buildString {
                append("if [ -d ${quote(target.stickersPath)} ]; then ")
                append("for f in ${quote(target.stickersPath)}/*.webp ${quote(target.stickersPath)}/*.was; do ")
                append("[ -f \"\$f\" ] && cp -p \"\$f\" ${quote(stageStickers.absolutePath)}/; done; ")
                append("fi; ")
                append("if [ -d ${quote(target.soundsPath)} ]; then ")
                append("for s in ${quote(target.soundsPath)}/*; do ")
                append("[ -f \"\$s\" ] && cp -p \"\$s\" ${quote(stageSounds.absolutePath)}/; done; ")
                append("fi; ")
                append("chmod -R a+rX ${quote(stageRoot.absolutePath)}")
            }
            exec(copyCmd)

            val stickerFiles = stageStickers.listFiles()?.filter { it.isFile && it.length() > 0L }.orEmpty()
            val soundFiles = stageSounds.listFiles()?.filter { it.isFile && it.length() > 0L }.orEmpty()

            if (stickerFiles.isEmpty() && soundFiles.isEmpty()) {
                return BackupResult(false, null, 0, 0, "Nenhuma figurinha encontrada para backup nesta conta.")
            }

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outZip = File(outDir, "wa_ni_stickers_backup_$stamp.zip")
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
                // 1. manifest.json
                val manifest = JSONObject().apply {
                    put("version", 1)
                    put("createdAt", System.currentTimeMillis())
                    put("packageName", target.packageName)
                    put("accountName", target.name ?: "")
                    put("phone", target.phone ?: "")
                    put("stickerCount", stickerFiles.size)
                    put("soundCount", soundFiles.size)
                }.toString(2).toByteArray(Charsets.UTF_8)
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(manifest)
                zos.closeEntry()

                // 2. stickers.db
                if (dbCopy.exists() && dbCopy.length() > 0L) {
                    addFileToZip(zos, dbCopy, "db/stickers.db")
                }

                // 3. All .webp / .was stickers
                for (f in stickerFiles) {
                    addFileToZip(zos, f, "stickers/${f.name}")
                }

                // 4. All sound sticker .opus/.ogg files
                for (s in soundFiles) {
                    addFileToZip(zos, s, "sounds/${s.name}")
                }
            }

            BackupResult(
                ok = true,
                zipFile = outZip,
                stickerCount = stickerFiles.size,
                soundCount = soundFiles.size,
                message = "Backup salvo: ${stickerFiles.size} figurinhas e ${soundFiles.size} áudios em ${outZip.name}"
            )
        } catch (t: Throwable) {
            BackupResult(false, null, 0, 0, "Erro ao fazer backup das figurinhas: ${t.message}")
        } finally {
            runCatching { stageRoot.deleteRecursively() }
            clearCache(context)
        }
    }

    /**
     * Restores ALL stickers, sound-sticker audio files, and `starred_stickers` entries from a backup ZIP.
     */
    fun restoreAllStickersFromZip(
        context: Context,
        target: StickerTarget,
        zipFile: File
    ): RestoreZipResult {
        if (!isRootAvailable) {
            return RestoreZipResult(false, 0, 0, 0, "Acesso Root necessário para restaurar backup de figurinhas.")
        }
        if (!zipFile.exists() || zipFile.length() < 22L) {
            return RestoreZipResult(false, 0, 0, 0, "Arquivo de backup inválido ou vazio.")
        }

        val stageRoot = File(context.cacheDir, "sticker_restore_zip_${System.currentTimeMillis()}").apply { mkdirs() }
        return try {
            val stageStickers = File(stageRoot, "stickers").apply { mkdirs() }
            val stageSounds = File(stageRoot, "sounds").apply { mkdirs() }
            var backupDbFile: File? = null
            var extractedStickers = 0
            var extractedSounds = 0

            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name.replace('\\', '/')
                    val baseName = name.substringAfterLast('/')
                    if (baseName.isBlank() || baseName.contains("..")) continue

                    val dest: File? = when {
                        name == "db/stickers.db" -> File(stageRoot, "backup_stickers.db").also { backupDbFile = it }
                        name.startsWith("stickers/") && (baseName.endsWith(".webp") || baseName.endsWith(".was")) -> {
                            extractedStickers++
                            File(stageStickers, baseName)
                        }
                        name.startsWith("sounds/") -> {
                            extractedSounds++
                            File(stageSounds, baseName)
                        }
                        else -> null
                    }
                    if (dest != null) {
                        FileOutputStream(dest).use { out ->
                            while (true) {
                                val r = zis.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }

            if (extractedStickers == 0 && extractedSounds == 0 && backupDbFile == null) {
                return RestoreZipResult(false, 0, 0, 0, "O arquivo ZIP não contém figurinhas ou áudios válidos.")
            }

            runRoot("am force-stop --user ${target.userId} ${target.packageName}")

            // Detect WhatsApp app UID:GID so restored files have exact ownership
            val ownerSpec = exec("stat -c %u:%g ${quote(target.dir)}").output?.trim().orEmpty()
            val copyBackCmd = buildString {
                append("mkdir -p ${quote(target.stickersPath)} ${quote(target.soundsPath)} && ")
                if (extractedStickers > 0) {
                    append("cp -f ${quote(stageStickers.absolutePath)}/* ${quote(target.stickersPath)}/ && ")
                }
                if (extractedSounds > 0) {
                    append("cp -f ${quote(stageSounds.absolutePath)}/* ${quote(target.soundsPath)}/ && ")
                }
                if (ownerSpec.contains(":")) {
                    append("chown -R $ownerSpec ${quote(target.stickersPath)} && ")
                }
                append("chmod 770 ${quote(target.stickersPath)} ${quote(target.soundsPath)} && ")
                append("chmod 660 ${quote(target.stickersPath)}/*.webp ${quote(target.stickersPath)}/*.was 2>/dev/null; ")
                append("chmod 660 ${quote(target.soundsPath)}/* 2>/dev/null; true")
            }
            runRoot(copyBackCmd)

            // Merge starred_stickers from backup db (preserving exact metadata/enc_hash/direct_path) + re-index disk
            val currentDb = copyToCache(context, target.dbPath, "stickers.db")
            var mergedCount = 0
            openDatabase(currentDb).use { db ->
                val targetCols = getTableColumns(db, "starred_stickers")
                if ("plaintext_hash" in targetCols && backupDbFile != null && backupDbFile!!.exists()) {
                    runCatching {
                        db.execSQL("ATTACH DATABASE ? AS bak_db", arrayOf(backupDbFile!!.absolutePath))
                        val bakCols = LinkedHashSet<String>()
                        db.rawQuery("PRAGMA bak_db.table_info(starred_stickers)", null).use { c ->
                            val idx = c.getColumnIndex("name")
                            while (c.moveToNext()) if (idx >= 0) c.getString(idx)?.let(bakCols::add)
                        }
                        val commonCols = targetCols.filter { it in bakCols }
                        if ("plaintext_hash" in commonCols) {
                            val colCsv = commonCols.joinToString(", ")
                            db.execSQL("INSERT OR IGNORE INTO starred_stickers ($colCsv) SELECT $colCsv FROM bak_db.starred_stickers")
                            db.rawQuery("SELECT changes()", null).use { c ->
                                if (c.moveToFirst()) mergedCount += c.getInt(0)
                            }
                        }
                        db.execSQL("DETACH DATABASE bak_db")
                    }
                }
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
            }
            pushDbBackToWhatsApp(target, currentDb)

            // Also re-index any restored files on disk that weren't in starred_stickers yet
            val extraIndexed = runCatching { restore(context, target) }.getOrDefault(0)
            val totalIndexed = mergedCount + extraIndexed

            RestoreZipResult(
                ok = true,
                restoredFiles = extractedStickers,
                restoredSounds = extractedSounds,
                indexedStarred = totalIndexed,
                message = "Restaurado! $extractedStickers figurinhas, $extractedSounds áudios 🔊 e $totalIndexed entradas nas Favoritas."
            )
        } catch (t: Throwable) {
            RestoreZipResult(false, 0, 0, 0, "Erro ao restaurar backup: ${t.message}")
        } finally {
            runCatching { stageRoot.deleteRecursively() }
            clearCache(context)
        }
    }

    private fun pushDbBackToWhatsApp(target: StickerTarget, localDb: File) {
        val source = quote(target.dbPath)
        val backup = quote(target.dbPath + ".wae_bak")
        runRoot(
            "am force-stop --user ${target.userId} ${target.packageName}; " +
                    "{ [ -f $backup ] || cp -p $source $backup; } && " +
                    "cat ${quote(localDb.absolutePath)} > $source && " +
                    "rm -f ${quote(target.dbPath + "-wal")} ${quote(target.dbPath + "-shm")}"
        )
    }

    private fun addFileToZip(zos: ZipOutputStream, file: File, entryName: String) {
        zos.putNextEntry(ZipEntry(entryName))
        FileInputStream(file).use { fis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                zos.write(buf, 0, n)
            }
        }
        zos.closeEntry()
    }

    private fun insertDynamic(
        statement: SQLiteStatement,
        cols: List<String>,
        file: StickerFile,
        media: MediaInfo?
    ): Int {
        statement.clearBindings()
        cols.forEachIndexed { idx, col ->
            val bindIdx = idx + 1
            when (col) {
                "plaintext_hash" -> statement.bindString(bindIdx, file.hash)
                "timestamp" -> statement.bindLong(bindIdx, file.modifiedMs)
                "url" -> statement.bindNull(bindIdx)
                "enc_hash" -> statement.bindNullable(bindIdx, media?.encHash)
                "direct_path" -> statement.bindNullable(bindIdx, media?.directPath)
                "mimetype" -> statement.bindString(bindIdx, media?.mimeType ?: if (file.isLottie) MIME_LOTTIE else MIME_WEBP)
                "media_key" -> statement.bindNullable(bindIdx, media?.mediaKey)
                "file_size" -> statement.bindLong(bindIdx, file.size)
                "width" -> statement.bindLong(bindIdx, (media?.width?.takeIf { it > 0 } ?: file.width).toLong())
                "height" -> statement.bindLong(bindIdx, (media?.height?.takeIf { it > 0 } ?: file.height).toLong())
                "is_first_party", "is_avatar", "is_fun_sticker", "premium" -> statement.bindLong(bindIdx, 0L)
                "is_lottie" -> statement.bindLong(bindIdx, if (file.isLottie) 1L else 0L)
                else -> statement.bindNull(bindIdx)
            }
        }
        return statement.executeUpdateDelete()
    }

    private fun SQLiteStatement.bindNullable(index: Int, value: String?) {
        if (value == null) bindNull(index) else bindString(index, value)
    }

    private fun listStickerFiles(target: StickerTarget): List<StickerFile> {
        val command = "(cd ${quote(target.stickersPath)} 2>/dev/null && " +
                "for f in *.webp *.was; do [ -f \"\$f\" ] || continue; " +
                "b64=\$(head -c 30 \"./\$f\" | base64 2>/dev/null | tr -d '\\r\\n'); " +
                "echo \"\$f|\$(stat -c %s:%Y \"./\$f\")|\$b64\"; done)"
        val output = exec(command).output ?: return emptyList()
        return output.lines().mapNotNull { line -> parseStickerFile(line.trim()) }
    }

    private fun parseStickerFile(line: String): StickerFile? {
        val parts = line.split("|")
        if (parts.size < 2) return null
        val name = parts[0]
        val isLottie = name.endsWith(".was")
        val hash = name.substringBeforeLast(".").replace('-', '/')
        if (hash.length != 44) return null
        val size = parts[1].substringBefore(":").toLongOrNull() ?: return null
        val modified = parts[1].substringAfter(":").toLongOrNull() ?: 0L
        val header = parts.getOrNull(2)?.takeIf { it.isNotBlank() }?.let {
            runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull()
        }
        val dimensions = if (isLottie) null else header?.let(::webpDimensions)
        return StickerFile(
            hash = hash,
            isLottie = isLottie,
            size = size,
            modifiedMs = modified * 1000,
            width = dimensions?.first ?: DEFAULT_SIZE,
            height = dimensions?.second ?: DEFAULT_SIZE
        )
    }

    private fun webpDimensions(b: ByteArray): Pair<Int, Int>? {
        if (b.size < 30 || String(b, 0, 4) != "RIFF" || String(b, 8, 4) != "WEBP") return null
        fun u8(i: Int) = b[i].toInt() and 0xff
        fun le24(i: Int) = u8(i) or (u8(i + 1) shl 8) or (u8(i + 2) shl 16)
        return when (String(b, 12, 4)) {
            "VP8X" -> (le24(24) + 1) to (le24(27) + 1)
            "VP8 " -> ((u8(26) or (u8(27) shl 8)) and 0x3fff) to ((u8(28) or (u8(29) shl 8)) and 0x3fff)
            "VP8L" -> {
                val bits = le24(21) or (u8(24) shl 24)
                ((bits and 0x3fff) + 1) to (((bits shr 14) and 0x3fff) + 1)
            }

            else -> null
        }
    }

    private fun readMediaInfo(
        context: Context,
        target: StickerTarget,
        hashes: Set<String>
    ): Map<String, MediaInfo> = runCatching {
        val db = copyToCache(context, target.msgstorePath, "msgstore.db")
        val result = HashMap<String, MediaInfo>()
        openDatabase(db).use { database ->
            database.rawQuery(SELECT_MEDIA, null).use { cursor ->
                while (cursor.moveToNext()) {
                    val hash = cursor.getString(0)
                    if (hash !in hashes || hash in result) continue
                    result[hash] = MediaInfo(
                        encHash = cursor.getString(1),
                        mediaKey = Base64.encodeToString(cursor.getBlob(2), Base64.NO_WRAP),
                        directPath = cursor.getString(3),
                        mimeType = cursor.getString(4),
                        width = cursor.getInt(5),
                        height = cursor.getInt(6)
                    )
                }
            }
        }
        result
    }.getOrDefault(emptyMap())

    private fun copyToCache(context: Context, source: String, name: String): File {
        val workDir = File(context.cacheDir, "sticker_restore").apply { mkdirs() }
        val db = File(workDir, name).apply { delete(); createNewFile() }
        val wal = File(workDir, "$name-wal").apply { delete(); createNewFile() }
        File(workDir, "$name-shm").delete()
        runRoot(
            "cat ${quote(source)} > ${quote(db.absolutePath)} && " +
                    "if [ -f ${quote("$source-wal")} ]; then " +
                    "cat ${quote("$source-wal")} > ${quote(wal.absolutePath)}; fi"
        )
        if (wal.length() == 0L) wal.delete()
        if (db.length() == 0L) throw IllegalStateException("Unable to copy $source")
        return db
    }

    private fun clearCache(context: Context) {
        File(context.cacheDir, "sticker_restore").deleteRecursively()
    }

    private fun openDatabase(file: File): SQLiteDatabase = SQLiteDatabase.openDatabase(
        file.absolutePath,
        null,
        SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
    )

    private fun SQLiteDatabase.hashes(sql: String): Set<String> =
        rawQuery(sql, null).use { cursor ->
            HashSet<String>().apply { while (cursor.moveToNext()) cursor.getString(0)?.let(::add) }
        }

    private fun runRoot(command: String) {
        val result = exec(command)
        if (result.code != 0) {
            throw IllegalStateException(result.error ?: "Root command failed (${result.code})")
        }
    }

    private class ShellOutput(val code: Int, val output: String?, val error: String?)

    private var shell: Shell? = null

    @Synchronized
    private fun rootShell(): Shell? {
        shell?.takeIf { it.isAlive }?.let { return it }
        return runCatching { Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER).build() }
            .getOrNull()
            ?.takeIf { it.isRoot }
            .also { shell = it }
    }

    private fun exec(command: String): ShellOutput {
        val shell = rootShell() ?: return ShellOutput(-1, null, "Root access denied or not available")
        val result = shell.newJob().add(command).to(ArrayList(), ArrayList()).exec()
        return ShellOutput(
            result.code,
            result.out.joinToString("\n").trim().ifEmpty { null },
            result.err.joinToString("\n").trim().ifEmpty { null }
        )
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
