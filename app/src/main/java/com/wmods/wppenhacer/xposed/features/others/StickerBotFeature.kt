package com.wmods.wppenhacer.xposed.features.others

import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import java.text.Normalizer
import androidx.core.content.ContextCompat
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.wmods.wppenhacer.BuildConfig
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.receivers.WAFReceiver
import com.wmods.wppenhacer.utils.SoundBotClient
import com.wmods.wppenhacer.utils.StickerBotConsole
import com.wmods.wppenhacer.utils.WebpStickerEncoder
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener
import com.wmods.wppenhacer.xposed.features.providers.ContextMenuActionProvider
import com.wmods.wppenhacer.xposed.utils.AudioOpusConverter
import com.wmods.wppenhacer.xposed.utils.HKDF
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Integrated Xposed Sticker & Sound-Sticker Bot.
 *
 * Runs 100% inside WhatsApp with zero pairing and 0% idle battery drain:
 * - Intercepts !s, !fig, !som, !ajuda in captions, replies, and follow-up messages
 * - Supports self-chat, private chats with other contacts, and optional group chats
 * - Converts images & videos to 512x512 WebP (static or animated) + 48kHz Opus voice note
 * - Saves to Starred Stickers (Favorites) and sends directly in the background without opening
 *   any preview Activity or restarting WhatsApp
 */
class StickerBotFeature(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    private enum class BotCmd { STICKER, SOUND_STICKER, LIMITS }

    private data class ResolvedMediaPair(
        val visualFile: File?,
        val visualType: Int,
        val isGif: Boolean,
        val isVideo: Boolean,
        val separateAudioFile: File? = null,
        val sourceRowId: Long = -1L
    )

    private data class MediaResolutionResult(
        val batch: List<ResolvedMediaPair>,
        val expiredByAgeLimit: Boolean = false,
        val pendingOwnMedia: Boolean = false,
        val anchorRowId: Long = -1L
    )

    private data class AlbumRowMeta(
        val rowId: Long,
        val messageType: Int,
        val fromMe: Int,
        val timestamp: Long,
        val senderJidRowId: Long,
        val text: String
    )

    private val botBootTimeMs: Long = System.currentTimeMillis()

    private val completedKeys: MutableSet<String> =
        Collections.synchronizedSet(object : LinkedHashSet<String>() {
            override fun add(element: String): Boolean {
                val added = super.add(element)
                if (size > 400) {
                    val it = iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                return added
            }
        })

    private val inProgressKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val activeCommandRows: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val completedCommandRows: MutableSet<Long> =
        Collections.synchronizedSet(object : LinkedHashSet<Long>() {
            override fun add(element: Long): Boolean {
                val added = super.add(element)
                if (size > 400) {
                    val it = iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                return added
            }
        })

    // Unified active-media lock shared between Reaction-Tray buttons and Chat Commands:
    // prevents creating duplicate stickers of the same image/video/album while an operation is already running!
    private val activeMediaLocks: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun buildMediaLockTokens(
        rowIds: Collection<Long> = emptyList(),
        keyIds: Collection<String> = emptyList(),
        files: Collection<File> = emptyList()
    ): Set<String> {
        val out = LinkedHashSet<String>()
        for (r in rowIds) {
            if (r > 0L) out.add("row:$r")
        }
        for (k in keyIds) {
            val clean = k.trim()
            if (clean.isNotEmpty() && !clean.startsWith("row_")) {
                out.add("key:$clean")
            }
        }
        for (f in files) {
            out.add("file:${f.absolutePath}")
        }
        return out
    }

    private fun tryAcquireMediaLocks(tokens: Set<String>, holder: MutableSet<String>): Boolean {
        if (tokens.isEmpty()) return true
        synchronized(activeMediaLocks) {
            if (tokens.any { activeMediaLocks.contains(it) }) {
                return false
            }
            activeMediaLocks.addAll(tokens)
            holder.addAll(tokens)
            return true
        }
    }

    private fun expandHeldMediaLocks(holder: MutableSet<String>, extraTokens: Set<String>): Boolean {
        if (extraTokens.isEmpty()) return true
        synchronized(activeMediaLocks) {
            val fresh = extraTokens.filterNot { holder.contains(it) }
            if (fresh.any { activeMediaLocks.contains(it) }) {
                return false
            }
            activeMediaLocks.addAll(fresh)
            holder.addAll(fresh)
            return true
        }
    }

    private fun releaseMediaLocks(holder: Set<String>) {
        if (holder.isEmpty()) return
        synchronized(activeMediaLocks) {
            activeMediaLocks.removeAll(holder)
        }
    }

    // Zero-battery worker pool: 1 thread max, terminates completely after 15s idle
    private val botWorker = ThreadPoolExecutor(
        1,
        1,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { runnable ->
        Thread(runnable, "WaeStickerBot").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sendingBotVoiceNote = ThreadLocal<Boolean>()
    private val sendingBotSticker = ThreadLocal<Boolean>()

    @Volatile
    private var mediaTypeMethod: Method? = null

    @Volatile
    private var mediaSenderInstance: Any? = null

    @Volatile
    private var mediaTaskRunnerMethod: Method? = null

    @Volatile
    private var mediaTaskRunnerInstance: Any? = null

    @Volatile
    private var originFMessageField: Field? = null

    @Volatile
    private var stickerModelClass: Class<*>? = null

    @Volatile
    private var stickerSenderMethods: List<Method> = emptyList()

    private val stickerSenderInstances = ConcurrentHashMap<Class<*>, Any>()

    private val mediaSenderRequiredNonNullIndices: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    private val stickerSenderRequiredNonNullIndices = ConcurrentHashMap<Method, MutableSet<Int>>()

    @Volatile
    private var stickerFieldMap: Map<String, Field> = emptyMap()

    @Volatile
    private var concreteMediaDataClass: Class<*>? = null

    @Volatile
    private var liveStickersDb: SQLiteDatabase? = null

    @Volatile
    private var liveMsgStoreDb: SQLiteDatabase? = null

    @Volatile
    private var readOnlyMsgStoreFallback: SQLiteDatabase? = null

    private fun captureLiveMsgStoreDb(db: SQLiteDatabase) {
        liveMsgStoreDb = db
        val ro = readOnlyMsgStoreFallback
        if (ro != null && ro !== db) {
            readOnlyMsgStoreFallback = null
            runCatching { if (ro.isOpen) ro.close() }
        }
    }

    private fun getActiveMsgStoreDb(preferred: SQLiteDatabase? = null): SQLiteDatabase? {
        preferred?.takeIf { it.isOpen }?.let { return it }
        liveMsgStoreDb?.takeIf { it.isOpen }?.let { return it }
        readOnlyMsgStoreFallback?.takeIf { it.isOpen }?.let { return it }
        return synchronized(this) {
            liveMsgStoreDb?.takeIf { it.isOpen }?.let { return@synchronized it }
            readOnlyMsgStoreFallback?.takeIf { it.isOpen }?.let { return@synchronized it }
            runCatching {
                val dbFile = File(Utils.getAccountDataDir(), "databases/msgstore.db")
                if (dbFile.exists()) {
                    SQLiteDatabase.openDatabase(
                        dbFile.absolutePath,
                        null,
                        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                    ).also { readOnlyMsgStoreFallback = it }
                } else {
                    null
                }
            }.getOrNull()
        }
    }

    override fun doHook() {
        loadCompletedKeysFromDisk()
        resolveInternalSenders()
        hookContentResolverForBotFiles()
        hookDatabaseMessageCommands()
        registerContextMenuShortcuts()
        registerStudioBroadcastReceiver()
    }

    private fun getMaxCaptureAgeMinutes(): Int =
        xprefs.getInt(PREF_BOT_MAX_AGE_MINUTES, 30).coerceIn(1, 30)

    private fun getMaxCaptureAgeMs(): Long =
        getMaxCaptureAgeMinutes() * 60_000L

    private fun loadCompletedKeysFromDisk() {
        runCatching {
            val f = File(File(Utils.application.cacheDir, "sticker_bot").apply { mkdirs() }, "completed_keys.txt")
            if (f.exists()) {
                f.readLines().takeLast(400).filter { it.isNotBlank() }.forEach { completedKeys.add(it) }
            }
        }
    }

    private fun markCommandCompleted(keyId: String) {
        if (!completedKeys.add(keyId)) return
        runCatching {
            val dir = File(Utils.application.cacheDir, "sticker_bot").apply { mkdirs() }
            val f = File(dir, "completed_keys.txt")
            synchronized(completedKeys) {
                f.writeText(completedKeys.joinToString("\n"), Charsets.UTF_8)
            }
        }
    }

    private fun isBotEnabled(): Boolean = xprefs.getBoolean(PREF_BOT_ENABLED, true)

    private fun isSoundEngineEnabled(): Boolean =
        xprefs.getBoolean(PREF_SOUND_ENGINE_ENABLED, true)

    private fun isContextShortcutEnabled(): Boolean =
        xprefs.getBoolean(PREF_BOT_CONTEXT_SHORTCUT, true)

    private fun canProcessCommand(fromMe: Boolean, chatJid: String): Boolean {
        if (fromMe) return true
        if (xprefs.getBoolean(PREF_BOT_SELF_ONLY, false)) return false
        val isGroup = chatJid.endsWith("@g.us")
        return if (isGroup) {
            xprefs.getBoolean(PREF_BOT_ALLOW_GROUPS, false)
        } else {
            xprefs.getBoolean(PREF_BOT_ALLOW_PRIVATE, true)
        }
    }

    private fun getPackName(): String =
        xprefs.getString(PREF_BOT_PACK, "WA-NI-ULTRA")?.takeIf { it.isNotBlank() } ?: "WA-NI-ULTRA"

    private fun getAuthorName(): String =
        xprefs.getString(PREF_BOT_AUTHOR, "@NickC137")?.takeIf { it.isNotBlank() } ?: "@NickC137"

    /**
     * Resolves internal WhatsApp media & sticker sending methods during [doHook] while DexKit is open.
     */
    private fun resolveInternalSenders() {
        runCatching {
            val mMethod = Unobfuscator.loadMediaTypeMethod(classLoader)
            mMethod.isAccessible = true
            mediaTypeMethod = mMethod

            if (!Modifier.isStatic(mMethod.modifiers)) {
                mMethod.declaringClass.resolve().constructor {}.hookAll {
                    after {
                        if (instance != null) mediaSenderInstance = instance
                    }
                }
            }

            mMethod.hook {
                before {
                    if (instance != null) mediaSenderInstance = instance
                    if (sendingBotVoiceNote.get() == true) {
                        val intPositions = ReflectionUtils.findInstancesOfType(
                            args,
                            Int::class.javaObjectType
                        )
                        if (intPositions.size >= 2) {
                            args[intPositions[0].first] = MEDIA_TYPE_AUDIO
                            args[intPositions[1].first] = AUDIO_ORIGIN_VOICE_NOTE
                        }
                    } else if (sendingBotSticker.get() == true) {
                        val intPositions = ReflectionUtils.findInstancesOfType(
                            args,
                            Int::class.javaObjectType
                        )
                        if (intPositions.isNotEmpty()) {
                            args[intPositions[0].first] = MEDIA_TYPE_STICKER
                            if (intPositions.size >= 2) {
                                args[intPositions[1].first] = 0
                            }
                        }
                    }
                }
            }
        }.onFailure { logDebug("resolveInternalSenders: mediaTypeMethod", it) }

        runCatching {
            val runner = Unobfuscator.loadMediaTaskRunnerMethod(classLoader)
            if (runner != null) {
                runner.isAccessible = true
                mediaTaskRunnerMethod = runner
                if (!Modifier.isStatic(runner.modifiers)) {
                    runner.declaringClass.resolve().constructor {}.hookAll {
                        after {
                            if (instance != null) mediaTaskRunnerInstance = instance
                        }
                    }
                }
            }
        }.onFailure { logDebug("resolveInternalSenders: mediaTaskRunnerMethod", it) }

        runCatching {
            originFMessageField = Unobfuscator.loadOriginFMessageField(classLoader).apply {
                isAccessible = true
            }
        }.onFailure { logDebug("resolveInternalSenders: originFMessageField", it) }

        runCatching {
            concreteMediaDataClass = Unobfuscator.loadConcreteMediaDataClass(classLoader)
        }.onFailure { logDebug("resolveInternalSenders: concreteMediaDataClass", it) }

        runCatching {
            val sClass = Unobfuscator.loadStickerModelClass(classLoader)
            stickerModelClass = sClass
            if (sClass != null) {
                stickerFieldMap = runCatching { Unobfuscator.getAllMapFields(sClass) }.getOrNull().orEmpty()
            }
            val sMethod = Unobfuscator.loadStickerSenderMethod(classLoader)
            if (sMethod != null) {
                sMethod.isAccessible = true
                stickerSenderMethods = listOf(sMethod)
            }
        }.onFailure { logDebug("resolveInternalSenders: stickerSender", it) }
    }

    /**
     * Allows `file://` URIs generated by the bot in cacheDir or files/Stickers to answer
     * [ContentResolver.getType] and [ContentResolver.query] just like `content://` URIs.
     */
    private fun hookContentResolverForBotFiles() {
        runCatching {
            ContentResolver::class.java.resolve().method {
                name = "getType"
                parameters(Uri::class.java)
            }.hookAll {
                before {
                    val uri = args.getOrNull(0) as? Uri ?: return@before
                    val path = uri.path ?: return@before
                    if (path.contains("/sticker_bot/") || path.contains("/Stickers/") || path.contains("voice_note_")) {
                        when {
                            path.endsWith(".webp", ignoreCase = true) -> result = "image/webp"
                            path.endsWith(".opus", ignoreCase = true) || path.endsWith(".ogg", ignoreCase = true) ->
                                result = "audio/ogg; codecs=opus"
                        }
                    }
                }
            }

            ContentResolver::class.java.resolve().method {
                name = "query"
            }.hookAll {
                before {
                    val uri = args.getOrNull(0) as? Uri ?: return@before
                    if (uri.scheme != "file") return@before
                    val path = uri.path ?: return@before
                    if (!path.contains("/sticker_bot/") && !path.contains("/Stickers/") && !path.contains("voice_note_")) {
                        return@before
                    }
                    val file = File(path)
                    if (!file.exists()) return@before
                    val cursor = MatrixCursor(arrayOf("_display_name", "_size", "_data"))
                    cursor.addRow(arrayOf<Any>(file.name, file.length(), file.absolutePath))
                    result = cursor
                }
            }
        }.onFailure { logDebug(it) }
    }

    private fun hookDatabaseMessageCommands() {
        SQLiteDatabase::class.java.resolve().method {
            name = "insertWithOnConflict"
        }.hookAll {
            after {
                val db = instance as? SQLiteDatabase ?: return@after
                val path = db.path ?: return@after
                if (path.endsWith("/stickers.db")) {
                    liveStickersDb = db
                    return@after
                }
                if (path.endsWith("/msgstore.db")) {
                    captureLiveMsgStoreDb(db)
                }
                if (!isBotEnabled() || !path.endsWith("/msgstore.db")) return@after
                val rowId = (result as? Number)?.toLong() ?: return@after
                if (rowId <= 0L) return@after
                val table = args.getOrNull(0) as? String ?: return@after
                val values = args.getOrNull(2) as? ContentValues ?: return@after

                when (table) {
                    "message" -> inspectInsertedMessage(db, rowId, values)
                    "message_media" -> {
                        val filePath = values.getAsString("file_path")
                        val msgRowId = values.getAsLong("message_row_id") ?: -1L
                        if (!filePath.isNullOrBlank() && msgRowId > 0L) {
                            inspectMessageById(db, msgRowId)
                        }
                    }
                    "message_text" -> {
                        val text = values.getAsString("text")?.trim().orEmpty()
                        val msgRowId = values.getAsLong("message_row_id") ?: rowId
                        if (isCommandCandidate(text) && msgRowId > 0L) {
                            inspectMessageById(db, msgRowId, text)
                        }
                    }
                    "message_quoted", "message_quoted_media" -> {
                        val msgRowId = values.getAsLong("message_row_id") ?: -1L
                        if (msgRowId > 0L) {
                            inspectMessageById(db, msgRowId)
                        }
                    }
                }
            }
        }

        SQLiteDatabase::class.java.resolve().method {
            name = "updateWithOnConflict"
        }.hookAll {
            after {
                val db = instance as? SQLiteDatabase ?: return@after
                val path = db.path ?: return@after
                if (path.endsWith("/msgstore.db")) {
                    captureLiveMsgStoreDb(db)
                }
                if (!isBotEnabled() || !path.endsWith("/msgstore.db")) return@after
                val table = args.getOrNull(0) as? String ?: return@after
                val values = args.getOrNull(1) as? ContentValues ?: return@after

                if (table == "message_media") {
                    val filePath = values.getAsString("file_path")
                    if (!filePath.isNullOrBlank()) {
                        var msgRowId = values.getAsLong("message_row_id") ?: -1L
                        if (msgRowId <= 0L) {
                            val whereArgs = args.getOrNull(3) as? Array<*>
                            msgRowId = whereArgs?.firstOrNull()?.toString()?.toLongOrNull() ?: -1L
                        }
                        if (msgRowId > 0L) {
                            inspectMessageById(db, msgRowId)
                        }
                    }
                } else if (table == "message") {
                    val updatedText = values.getAsString("text_data")?.trim().orEmpty()
                    if (isCommandCandidate(updatedText)) {
                        var msgRowId = values.getAsLong("_id") ?: -1L
                        if (msgRowId <= 0L) {
                            val whereArgs = args.getOrNull(3) as? Array<*>
                            msgRowId = whereArgs?.firstOrNull()?.toString()?.toLongOrNull() ?: -1L
                        }
                        if (msgRowId > 0L) {
                            inspectMessageById(db, msgRowId, updatedText)
                        }
                    }
                }
            }
        }
    }

    private fun isCommandCandidate(text: String): Boolean {
        return text.isNotEmpty() && text[0] == '/'
    }

    private fun isLiveCommandTimestampValid(cmdTimestamp: Long): Boolean {
        if (cmdTimestamp <= 0L) return false
        // Allow up to 5 minutes before boot so incoming videos recorded/uploaded right around app open aren't dropped
        if (cmdTimestamp < botBootTimeMs - 300_000L) return false
        val ageMs = System.currentTimeMillis() - cmdTimestamp
        // Respect configured capture age limit (up to 30m) and 3m future clock-skew tolerance for other contacts' phones
        val maxTriggerWindow = getMaxCaptureAgeMs()
        return ageMs in -180_000L..maxTriggerWindow
    }

    private fun inspectInsertedMessage(db: SQLiteDatabase, rowId: Long, values: ContentValues) {
        val text = values.getAsString("text_data")?.trim().orEmpty()
        if (!isCommandCandidate(text)) return

        val messageType = values.getAsInteger("message_type") ?: 0
        // Allow text (0), visual media (1, 3, 13), AND FMessageAlbum parent container rows (e.g. 73/83/101)
        if (messageType in setOf(2, 9, 15, 20, 64, 82)) return

        val ts = values.getAsLong("timestamp") ?: System.currentTimeMillis()
        if (!isLiveCommandTimestampValid(ts)) return

        val parsed = parseCommand(text) ?: return
        val fromMe = (values.getAsInteger("from_me") ?: 0) == 1
        val chatRowId = values.getAsLong("chat_row_id") ?: -1L
        val keyId = values.getAsString("key_id").orEmpty().ifEmpty { "row_$rowId" }

        scheduleCommandExecution(db, rowId, chatRowId, keyId, fromMe, messageType, parsed, text)
    }

    private fun inspectMessageById(
        db: SQLiteDatabase,
        msgRowId: Long,
        overrideText: String? = null
    ) {
        if (!db.isOpen) return
        runCatching {
            db.rawQuery(
                "SELECT text_data, from_me, key_id, chat_row_id, message_type, timestamp FROM message WHERE _id = ? LIMIT 1",
                arrayOf(msgRowId.toString())
            ).use { cursor ->
                if (!cursor.moveToFirst()) return
                val text = (overrideText ?: if (cursor.isNull(0)) "" else cursor.getString(0)).trim()
                if (!isCommandCandidate(text)) return
                val messageType = cursor.getInt(4)
                if (messageType in setOf(2, 9, 15, 20, 64, 82)) return
                val cmdTimestamp = if (cursor.isNull(5)) 0L else cursor.getLong(5)
                if (!isLiveCommandTimestampValid(cmdTimestamp)) return

                val parsed = parseCommand(text) ?: return
                val fromMe = cursor.getInt(1) == 1
                val keyId = (if (cursor.isNull(2)) "" else cursor.getString(2)).ifEmpty { "row_$msgRowId" }
                val chatRowId = cursor.getLong(3)

                scheduleCommandExecution(db, msgRowId, chatRowId, keyId, fromMe, messageType, parsed, text)
            }
        }
    }

    private fun scheduleCommandExecution(
        db: SQLiteDatabase,
        rowId: Long,
        chatRowId: Long,
        keyId: String,
        fromMe: Boolean,
        messageType: Int,
        parsed: BotCmd,
        rawText: String
    ) {
        if (completedKeys.contains(keyId)) return
        if (rowId > 0L && completedCommandRows.contains(rowId)) return
        if (!inProgressKeys.add(keyId)) return
        if (rowId > 0L && !activeCommandRows.add(rowId)) {
            inProgressKeys.remove(keyId)
            return
        }

        botWorker.execute {
            try {
                Thread.sleep(120L)
                processCommand(db, rowId, chatRowId, keyId, fromMe, messageType, parsed, rawText)
            } finally {
                inProgressKeys.remove(keyId)
                if (rowId > 0L) activeCommandRows.remove(rowId)
            }
        }
    }

    private fun registerContextMenuShortcuts() {
        ContextMenuActionProvider.registerMulti { activity, _, fMessages ->
            if (!isBotEnabled() || !isContextShortcutEnabled()) return@registerMulti emptyList()

            val activeDb = getActiveMsgStoreDb()
            val isInsideOpenedAlbum = activity.javaClass.name.contains("Album", ignoreCase = true)

            // Inside an opened album (`MediaAlbumActivity`), NEVER expand beyond the single long-pressed item!
            // In main chat, ONLY expand if WhatsApp itself linked the bubble as an official 4+ Album!
            val sqlAlbumRows: List<AlbumRowMeta> = if (!isInsideOpenedAlbum && fMessages.isNotEmpty() && activeDb != null && activeDb.isOpen) {
                resolveSqlAlbumForFMessages(fMessages, activeDb)
            } else {
                emptyList()
            }

            val rawMediaItems = fMessages.filter { fm ->
                val effType = resolveEffectiveMediaType(fm)
                !fm.isViewOnce && (
                    effType in setOf(1, 3, 13) ||
                        (fm.isMediaFile && effType !in setOf(2, 9, 20, 82))
                    )
            }
            // Preserve EVERY item explicitly selected by the user inside an opened album (MediaAlbumActivity)!
            val mediaItems = rawMediaItems

            if (mediaItems.isEmpty() && sqlAlbumRows.isEmpty()) return@registerMulti emptyList()

            val hasVideoFromSql = sqlAlbumRows.any { it.messageType == 3 }
            val hasVideoFromFMessages = mediaItems.any { fm ->
                val effType = resolveEffectiveMediaType(fm)
                val diskFile = runCatching { fm.mediaFile }.getOrNull()
                val isGifItem = effType == 13 || diskFile?.extension?.equals("gif", ignoreCase = true) == true
                !isGifItem && (effType == 3 || (diskFile != null && isVideoFile(diskFile)))
            }
            val hasVideoWithAudio = hasVideoFromSql || hasVideoFromFMessages

            val anchorFm = fMessages.firstOrNull()
            val actions = ArrayList<ContextMenuActionProvider.ContextMenuAction>(2)

            val dispatchContextSticker = { wantSound: Boolean ->
                val rowIds = ArrayList<Long>()
                val keyIds = ArrayList<String>()
                val files = ArrayList<File>()

                anchorFm?.let { afm ->
                    if (afm.rowId > 0L) rowIds.add(afm.rowId)
                    runCatching { afm.key.messageID }.getOrNull()?.let(keyIds::add)
                }
                for (fm in mediaItems) {
                    if (fm.rowId > 0L) rowIds.add(fm.rowId)
                    runCatching { fm.key.messageID }.getOrNull()?.let(keyIds::add)
                    runCatching { fm.mediaFile }.getOrNull()?.takeIf { it.exists() }?.let(files::add)
                }
                for (sr in sqlAlbumRows) {
                    if (sr.rowId > 0L) rowIds.add(sr.rowId)
                }
                if (rowIds.isEmpty() && activeDb != null && activeDb.isOpen) {
                    for (kid in keyIds) {
                        runCatching {
                            activeDb.rawQuery(
                                "SELECT _id FROM message WHERE key_id = ? ORDER BY _id DESC LIMIT 1",
                                arrayOf(kid)
                            ).use { c -> if (c.moveToFirst()) rowIds.add(c.getLong(0)) }
                        }
                    }
                }

                val initialTokens = buildMediaLockTokens(rowIds, keyIds, files)
                val heldLocks = LinkedHashSet<String>()
                if (!tryAcquireMediaLocks(initialTokens, heldLocks)) {
                    val busyMsg = "⏳ Esta mídia já está sendo transformada em figurinha! Aguarde terminar."
                    StickerBotConsole.emitFromXposed(Utils.application, busyMsg)
                    Utils.showToast(busyMsg, Toast.LENGTH_SHORT)
                } else {
                    if (wantSound) {
                        // Pre-wake On-Demand Baileys engine immediately on tap, even before waiting in queue
                        wakeBotEngineInBackground(Utils.application)
                    }
                    val pendingBefore = botWorker.activeCount + botWorker.queue.size
                    if (pendingBefore > 0) {
                        Utils.showToast(
                            "📥 Adicionado à fila ($pendingBefore em andamento)...",
                            Toast.LENGTH_SHORT
                        )
                    }
                    botWorker.execute {
                        try {
                            executeContextMenuStickerBatch(
                                mediaItems = mediaItems,
                                sqlAlbumRows = sqlAlbumRows,
                                anchorFm = anchorFm,
                                wantSound = wantSound,
                                heldLocks = heldLocks
                            )
                        } finally {
                            releaseMediaLocks(heldLocks)
                        }
                    }
                }
            }

            // Button 1: Compact "Figurinha" pill (for photos, GIFs, and videos WITHOUT sound)
            actions.add(
                ContextMenuActionProvider.ContextMenuAction(
                    title = "Figurinha",
                    icon = R.drawable.ic_media,
                    autoDismiss = true
                ) {
                    dispatchContextSticker(false)
                }
            )

            // Button 2: Compact "Fig. c/ Som" pill (shown whenever a held video or album contains video)
            if (hasVideoWithAudio) {
                actions.add(
                    ContextMenuActionProvider.ContextMenuAction(
                        title = "Fig. c/ Som",
                        icon = R.drawable.ic_sound_sticker,
                        autoDismiss = true
                    ) {
                        dispatchContextSticker(true)
                    }
                )
            }

            actions
        }
    }

    private fun resolveSqlAlbumForFMessages(
        fMessages: List<FMessageWpp>,
        db: SQLiteDatabase
    ): List<AlbumRowMeta> {
        var rowId = -1L
        var chatRowId = -1L
        for (fm in fMessages) {
            var candRow = fm.rowId
            var candChat = -1L
            runCatching {
                if (candRow > 0L) {
                    db.rawQuery(
                        "SELECT chat_row_id FROM message WHERE _id = ? LIMIT 1",
                        arrayOf(candRow.toString())
                    ).use { c ->
                        if (c.moveToFirst()) candChat = c.getLong(0)
                    }
                } else {
                    val keyId = runCatching { fm.key.messageID }.getOrNull()
                    if (!keyId.isNullOrBlank()) {
                        db.rawQuery(
                            "SELECT _id, chat_row_id FROM message WHERE key_id = ? ORDER BY _id DESC LIMIT 1",
                            arrayOf(keyId)
                        ).use { c ->
                            if (c.moveToFirst()) {
                                candRow = c.getLong(0)
                                candChat = c.getLong(1)
                            }
                        }
                    }
                }
            }
            if (candRow > 0L && candChat > 0L) {
                rowId = candRow
                chatRowId = candChat
                break
            }
        }
        if (rowId <= 0L || chatRowId <= 0L) return emptyList()
        // Long-pressing an Album bubble in main chat (`!isInsideOpenedAlbum`) may pass either the parent row
        // or any visible child row of that album bubble -> allow official 2+ album lookup ONLY.
        val cluster = expandAlbumCluster(
            db = db,
            chatRowId = chatRowId,
            anchorRowId = rowId,
            forwardOnly = false,
            allowChildToExpandParent = true
        )
        return if (cluster.size >= 2) cluster else emptyList()
    }

    private fun resolveAlbumReactionAnchorRowId(db: SQLiteDatabase?, candidateRowId: Long): Long {
        if (db == null || !db.isOpen || candidateRowId <= 0L) return candidateRowId
        return runCatching {
            db.rawQuery(
                "SELECT parent_message_row_id FROM message_association WHERE associated_message_row_id = ? LIMIT 1",
                arrayOf(candidateRowId.toString())
            ).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    val pid = c.getLong(0)
                    if (pid > 0L) pid else candidateRowId
                } else {
                    candidateRowId
                }
            }
        }.getOrDefault(candidateRowId)
    }

    private fun executeContextMenuStickerBatch(
        mediaItems: List<FMessageWpp>,
        sqlAlbumRows: List<AlbumRowMeta>,
        anchorFm: FMessageWpp?,
        wantSound: Boolean,
        heldLocks: MutableSet<String>
    ) {
        val app = Utils.application
        if (wantSound && !isSoundEngineEnabled()) {
            val msg = "🔊 Ative 'Ativar Figurinhas com Som' no Painel do Bot WA-NI-ULTRA para criar figurinhas com som!"
            StickerBotConsole.emitFromXposed(app, msg)
            Utils.showToast(msg, Toast.LENGTH_LONG)
            return
        }

        val activeDb = getActiveMsgStoreDb()
        val refFm = anchorFm ?: mediaItems.firstOrNull() ?: return
        val (resolvedChatJid, resolvedChatRowId) = resolveChatTargetForFMessage(refFm, activeDb)
        if (resolvedChatJid.isNullOrBlank()) {
            Utils.showToast("Não foi possível identificar o chat desta mídia.", Toast.LENGTH_SHORT)
            return
        }

        // Pre-wake On-Demand Baileys engine only when sound stickers are requested (silent stickers try native sender first)
        if (wantSound) {
            wakeBotEngineInBackground(app)
        }

        val useSqlAlbum = sqlAlbumRows.size >= 2 && sqlAlbumRows.size >= mediaItems.size && activeDb != null && activeDb.isOpen
        val totalCount = if (useSqlAlbum) {
            minOf(sqlAlbumRows.size, MAX_ALBUM_ITEMS)
        } else {
            minOf(mediaItems.size, MAX_ALBUM_ITEMS)
        }
        val isBatch = totalCount > 1

        val seedReactionRowId = when {
            refFm.rowId > 0L -> refFm.rowId
            useSqlAlbum -> sqlAlbumRows.first().rowId
            else -> -1L
        }
        val reactionAnchorRowId = resolveAlbumReactionAnchorRowId(activeDb, seedReactionRowId)
        val reactionAnchorKeyId = if (reactionAnchorRowId > 0L) {
            queryKeyIdByRowId(activeDb, reactionAnchorRowId)
        } else {
            runCatching { refFm.key.messageID }.getOrNull()
        }
        var lastSentReactionEmoji = ""
        fun emitBatchReaction(emoji: String, force: Boolean = false) {
            if (!force && emoji == lastSentReactionEmoji) return
            lastSentReactionEmoji = emoji
            val freshFm = resolveFMessageByRowOrKey(
                activeDb,
                reactionAnchorRowId,
                reactionAnchorKeyId,
                resolvedChatJid
            ) ?: refFm
            sendSafeReaction(freshFm, emoji)
        }

        if (isBatch) {
            Utils.showToast("📦 Processando álbum ($totalCount mídias)...", Toast.LENGTH_SHORT)
        }

        var successCount = 0
        var anySoundDelivered = false

        for (idx in 0 until totalCount) {
            try {
                emitBatchReaction(albumStepReactionEmoji(idx + 1, isBatch))

                if (idx > 0) {
                    Thread.sleep(350L)
                }

                val file: File?
                val effType: Int
                val quoteKeyId: String?

                if (useSqlAlbum) {
                    val meta = sqlAlbumRows[idx]
                    effType = meta.messageType
                    file = resolveSingleRowMediaFile(
                        activeDb!!,
                        meta.rowId,
                        meta.messageType,
                        allowCdnDownload = true,
                        maxPollAttempts = 18
                    )
                    quoteKeyId = queryKeyIdByRowId(activeDb, meta.rowId)
                } else {
                    val fm = mediaItems[idx]
                    effType = resolveEffectiveMediaType(fm)
                    file = resolveVisualFileForFMessage(fm, activeDb)
                    quoteKeyId = runCatching { fm.key.messageID }.getOrNull()?.takeIf { it.isNotBlank() }
                }

                if (file == null || !file.exists()) {
                    StickerBotConsole.emitFromXposed(app, "Item ${idx + 1}/$totalCount: mídia ainda não disponível.")
                    continue
                }
                expandHeldMediaLocks(
                    heldLocks,
                    buildMediaLockTokens(
                        keyIds = listOfNotNull(quoteKeyId),
                        files = listOf(file)
                    )
                )

                val isGifItem = effType == 13 ||
                    file.extension.equals("gif", ignoreCase = true) ||
                    file.parentFile?.name?.contains("Gif", ignoreCase = true) == true
                val isVidItem = isVideoFile(file) || effType == 3 || isGifItem
                // Automatic redirect: photos -> static sticker, GIFs/silent videos -> silent animated sticker, videos with audio -> sound sticker!
                val itemWithAudio = wantSound && isVidItem && !isGifItem
                val itemOpts = parseStickerOptions(
                    rawText = if (itemWithAudio) "/figsom" else "/fig",
                    isSoundCmd = itemWithAudio,
                    isVideo = isVidItem
                )

                val (ok, sentWithSound) = createAndDeliverSticker(
                    mediaFile = file,
                    separateAudioFile = null,
                    isVideo = isVidItem,
                    isGif = isGifItem,
                    withAudio = itemWithAudio,
                    options = itemOpts,
                    chatRawJid = resolvedChatJid,
                    chatRowId = resolvedChatRowId,
                    db = activeDb,
                    fromMe = true,
                    fMessage = null,
                    commandKeyId = quoteKeyId,
                    suppressPerItemToast = isBatch && idx < totalCount - 1,
                    manageReactionsInternally = false
                )
                if (ok) {
                    successCount++
                    if (sentWithSound) anySoundDelivered = true
                }
            } catch (itemErr: Throwable) {
                logDebug(itemErr)
                StickerBotConsole.emitFromXposed(app, "Aviso no item ${idx + 1}/$totalCount: ${itemErr.message}")
            }
        }

        val finalEmoji = when {
            successCount <= 0 -> "❌"
            anySoundDelivered -> "🔊"
            else -> "✅"
        }
        emitBatchReaction(finalEmoji, force = true)
    }

    private fun resolveEffectiveMediaType(fm: FMessageWpp): Int {
        val direct = fm.mediaType
        if (direct > 0) return direct
        val db = getActiveMsgStoreDb() ?: return direct
        if (!db.isOpen) return direct
        val rowId = fm.rowId
        if (rowId > 0L) {
            runCatching {
                db.rawQuery(
                    "SELECT message_type FROM message WHERE _id = ? LIMIT 1",
                    arrayOf(rowId.toString())
                ).use { c ->
                    if (c.moveToFirst()) return c.getInt(0)
                }
            }
        }
        val msgKeyId = runCatching { fm.key.messageID }.getOrNull()
        if (!msgKeyId.isNullOrBlank()) {
            runCatching {
                db.rawQuery(
                    "SELECT message_type FROM message WHERE key_id = ? ORDER BY _id DESC LIMIT 1",
                    arrayOf(msgKeyId)
                ).use { c ->
                    if (c.moveToFirst()) return c.getInt(0)
                }
            }
        }
        return direct
    }

    private fun resolveChatTargetForFMessage(
        fm: FMessageWpp,
        db: SQLiteDatabase?
    ): Pair<String?, Long> {
        var chatRowId = -1L
        var dbJid: String? = null
        if (db != null && db.isOpen) {
            val rowId = fm.rowId
            val msgKeyId = runCatching { fm.key.messageID }.getOrNull()
            runCatching {
                if (rowId > 0L) {
                    db.rawQuery(
                        "SELECT chat_row_id FROM message WHERE _id = ? LIMIT 1",
                        arrayOf(rowId.toString())
                    ).use { c ->
                        if (c.moveToFirst()) chatRowId = c.getLong(0)
                    }
                }
                if (chatRowId <= 0L && !msgKeyId.isNullOrBlank()) {
                    db.rawQuery(
                        "SELECT chat_row_id FROM message WHERE key_id = ? ORDER BY _id DESC LIMIT 1",
                        arrayOf(msgKeyId)
                    ).use { c ->
                        if (c.moveToFirst()) chatRowId = c.getLong(0)
                    }
                }
                if (chatRowId > 0L) {
                    dbJid = resolveChatJid(db, chatRowId)
                }
            }
        }
        val fallbackJid = runCatching {
            fm.key.remoteJid.userRawString ?: fm.key.remoteJid.phoneRawString
        }.getOrNull() ?: WppCore.getCurrentUserJid()?.let {
            it.userRawString ?: it.phoneRawString
        }
        return Pair(dbJid ?: fallbackJid, chatRowId)
    }

    private fun resolveVisualFileForFMessage(
        fm: FMessageWpp,
        db: SQLiteDatabase?
    ): File? {
        runCatching { fm.mediaFile }
            .getOrNull()
            ?.takeIf { it.exists() && it.length() > 0L }
            ?.let { return it }

        if (db == null || !db.isOpen) return null
        var targetRowId = fm.rowId
        var targetType = fm.mediaType
        if (targetRowId <= 0L) {
            val msgKeyId = runCatching { fm.key.messageID }.getOrNull()
            if (!msgKeyId.isNullOrBlank()) {
                runCatching {
                    db.rawQuery(
                        "SELECT _id, message_type FROM message WHERE key_id = ? ORDER BY _id DESC LIMIT 1",
                        arrayOf(msgKeyId)
                    ).use { c ->
                        if (c.moveToFirst()) {
                            targetRowId = c.getLong(0)
                            targetType = c.getInt(1)
                        }
                    }
                }
            }
        }
        if (targetRowId > 0L) {
            return resolveSingleRowMediaFile(db, targetRowId, targetType, allowCdnDownload = true)
        }
        return null
    }

    private fun registerStudioBroadcastReceiver() {
        runCatching {
            val filter = IntentFilter(ACTION_STUDIO_SEND_STICKER)
            ContextCompat.registerReceiver(
                Utils.application,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val webpPath = intent.getStringExtra(EXTRA_WEBP_PATH) ?: return
                        val opusPath = intent.getStringExtra(EXTRA_OPUS_PATH)
                        val targetPhone = intent.getStringExtra(EXTRA_TARGET_PHONE).orEmpty()
                        botWorker.execute {
                            handleStudioStickerBroadcast(webpPath, opusPath, targetPhone)
                        }
                    }
                },
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }.onFailure { logDebug(it) }
    }

    private fun handleStudioStickerBroadcast(webpPath: String, opusPath: String?, targetPhone: String) {
        val app = Utils.application
        try {
            val webpFile = File(webpPath)
            if (!webpFile.exists()) return
            val webpBytes = webpFile.readBytes()
            val sha256 = MessageDigest.getInstance("SHA-256").digest(webpBytes)
            val plainHash = Base64.encodeToString(sha256, Base64.NO_WRAP)

            val activeJid = WppCore.getCurrentUserJid()?.let {
                it.userRawString ?: it.phoneRawString
            }
            val phoneDigits = targetPhone.filter { it.isDigit() }
            val fallbackSelfJid = if (phoneDigits.length >= 10) {
                "$phoneDigits@s.whatsapp.net"
            } else {
                WppCore.getMyUserJid()?.let { it.phoneRawString ?: it.userRawString }
            }
            val targetJid = activeJid ?: fallbackSelfJid
            val opusFile = opusPath?.let(::File)?.takeIf { it.exists() && it.length() > 0 }
            if (opusFile != null) {
                val oggBytes = opusFile.readBytes()
                val sha = MessageDigest.getInstance("SHA-256").digest(oggBytes)
                val shaB64 = Base64.encodeToString(sha, Base64.NO_WRAP)
                SoundStickerEngine.saveLocalStickerSound(shaB64, oggBytes)
            }
            val isAnimated = isAnimatedWebpBytes(webpBytes)

            if (!targetJid.isNullOrBlank()) {
                val ok = deliverMediaToChat(
                    stickerFile = webpFile,
                    webpBytes = webpBytes,
                    plainHash = plainHash,
                    isAnimated = isAnimated,
                    durationMs = 3000L,
                    opusFile = opusFile,
                    separateAudioMode = false,
                    chatRawJid = targetJid,
                    chatRowId = -1L,
                    db = liveMsgStoreDb,
                    commandKeyId = null
                )
                if (ok) {
                    Utils.showToast("Figurinha enviada no chat!", Toast.LENGTH_SHORT)
                }
            }
        } catch (t: Throwable) {
            logDebug(t)
            StickerBotConsole.emitFromXposed(app, "Erro ao enviar figurinha: ${t.message}")
        }
    }

    private fun processCommand(
        db: SQLiteDatabase,
        rowId: Long,
        chatRowId: Long,
        keyId: String,
        fromMe: Boolean,
        messageType: Int,
        cmd: BotCmd,
        rawText: String
    ) {
        val heldLocks = LinkedHashSet<String>()
        try {
            val chatJid = resolveChatJid(db, chatRowId)
            if (chatJid.isNullOrEmpty() || chatJid == "status@broadcast") return

            if (!canProcessCommand(fromMe, chatJid)) {
                return
            }

            if (cmd == BotCmd.LIMITS) {
                markCommandCompleted(keyId)
                if (rowId > 0L) completedCommandRows.add(rowId)
                StickerBotConsole.emitFromXposed(Utils.application, "Comando /limites respondido em $chatJid")
                WppCore.sendMessageToJid(chatJid, LIMITS_MESSAGE)
                return
            }

            val earlyQuotedRowId = peekQuotedTargetRowId(db, rowId, messageType)
            val earlyAnchorRowId = if (earlyQuotedRowId > 0L) earlyQuotedRowId else rowId

            // Prevent duplicate sticker creation if this target media is ALREADY being processed
            // (whether triggered by a reaction-tray button OR by another chat command!)
            if (earlyQuotedRowId > 0L || messageType != 0) {
                val targetKey = queryKeyIdByRowId(db, earlyAnchorRowId)
                val earlyTokens = buildMediaLockTokens(
                    rowIds = listOf(earlyAnchorRowId),
                    keyIds = listOfNotNull(targetKey)
                )
                if (!tryAcquireMediaLocks(earlyTokens, heldLocks)) {
                    markCommandCompleted(keyId)
                    if (rowId > 0L) completedCommandRows.add(rowId)
                    val busyMsg = "⏳ Esta mídia já está sendo transformada em figurinha! Aguarde terminar."
                    StickerBotConsole.emitFromXposed(Utils.application, busyMsg)
                    if (fromMe) Utils.showToast(busyMsg, Toast.LENGTH_SHORT)
                    return
                }
            }

            // Immediately show ⏳ hourglass and wake On-Demand engine BEFORE media download/transcode!
            wakeBotEngineInBackground(Utils.application)
            val commandFm = resolveFMessageByRowOrKey(db, rowId, keyId, chatJid)
            val earlyReactionFm = if (earlyAnchorRowId != rowId) {
                resolveFMessageByRowOrKey(db, earlyAnchorRowId, null, chatJid) ?: commandFm
            } else {
                commandFm
            }
            sendSafeReaction(earlyReactionFm, "⏳")

            if (cmd == BotCmd.SOUND_STICKER && !isSoundEngineEnabled()) {
                markCommandCompleted(keyId)
                if (rowId > 0L) completedCommandRows.add(rowId)
                val offMsg = "🔊 Figurinhas com Som (/figsom | /ss) estão desativadas no Painel do Bot WA-NI-ULTRA."
                StickerBotConsole.emitFromXposed(Utils.application, offMsg)
                sendSafeReaction(earlyReactionFm, "❌")
                if (fromMe) Utils.showToast(offMsg, Toast.LENGTH_LONG)
                return
            }

            val resolution = resolveMediaBatchForCommand(
                db = db,
                messageRowId = rowId,
                chatRowId = chatRowId,
                messageType = messageType,
                wantSound = cmd == BotCmd.SOUND_STICKER
            )
            val rawBatch = resolution.batch.filter {
                (it.visualFile != null && it.visualFile.exists()) || it.sourceRowId > 0L
            }

            if (rawBatch.isEmpty()) {
                if (resolution.pendingOwnMedia) {
                    StickerBotConsole.emitFromXposed(
                        Utils.application,
                        "Aguardando o WhatsApp finalizar o processamento/download da mídia..."
                    )
                    return
                }
                markCommandCompleted(keyId)
                if (rowId > 0L) completedCommandRows.add(rowId)
                if (resolution.expiredByAgeLimit) {
                    val maxMin = getMaxCaptureAgeMinutes()
                    val expiredMsg = "⏱️ Mídia ignorada: mensagem mais antiga que o limite de $maxMin min configurado no bot."
                    StickerBotConsole.emitFromXposed(Utils.application, expiredMsg)
                    val targetExpiredFm = if (resolution.anchorRowId > 0L) {
                        resolveFMessageByRowOrKey(db, resolution.anchorRowId, null, chatJid) ?: earlyReactionFm
                    } else {
                        earlyReactionFm
                    }
                    sendSafeReaction(targetExpiredFm, "❌")
                    if (fromMe) Utils.showToast(expiredMsg, Toast.LENGTH_LONG)
                    return
                }
                val failTargetFm = if (resolution.anchorRowId > 0L) {
                    resolveFMessageByRowOrKey(db, resolution.anchorRowId, null, chatJid) ?: earlyReactionFm
                } else {
                    earlyReactionFm
                }
                sendSafeReaction(failTargetFm, "❌")
                if (messageType == 0) {
                    val msg = if (earlyQuotedRowId > 0L) {
                        "Não foi possível localizar/baixar os arquivos da mídia ou álbum marcado."
                    } else if (cmd == BotCmd.SOUND_STICKER) {
                        "Para */figsom* (*/ss*), envie um vídeo/álbum com o comando na legenda ou responda (marque) um vídeo com som."
                    } else {
                        "Para */fig* (*/s*), envie uma foto, vídeo, GIF ou álbum com o comando na legenda ou responda (marque) a mídia desejada."
                    }
                    StickerBotConsole.emitFromXposed(Utils.application, msg)
                    if (fromMe) {
                        Utils.showToast(msg.replace("*", ""), Toast.LENGTH_SHORT)
                    }
                }
                return
            }

            // Lock all resolved media rows/files so neither reaction buttons nor a second command can duplicate them
            val batchRowIds = rawBatch.mapNotNull { it.sourceRowId.takeIf { r -> r > 0L } }
            val batchKeyIds = batchRowIds.mapNotNull { r -> queryKeyIdByRowId(db, r) }
            val batchFiles = rawBatch.mapNotNull { it.visualFile }
            if (!expandHeldMediaLocks(heldLocks, buildMediaLockTokens(batchRowIds, batchKeyIds, batchFiles))) {
                markCommandCompleted(keyId)
                if (rowId > 0L) completedCommandRows.add(rowId)
                val busyMsg = "⏳ Esta mídia já está sendo transformada em figurinha! Aguarde terminar."
                StickerBotConsole.emitFromXposed(Utils.application, busyMsg)
                if (fromMe) Utils.showToast(busyMsg, Toast.LENGTH_SHORT)
                return
            }

            // Include ALL album/selected items (photos -> static sticker, GIFs/silent videos -> silent animated sticker, videos with audio -> sound sticker!)
            val mediaBatch = rawBatch

            markCommandCompleted(keyId)
            if (rowId > 0L) completedCommandRows.add(rowId)
            val seedAnchorRow = resolution.anchorRowId.takeIf { it > 0L }
                ?: rawBatch.first().sourceRowId.takeIf { it > 0L }
                ?: rowId
            val anchorRowForReaction = resolveAlbumReactionAnchorRowId(db, seedAnchorRow)
            val anchorKeyForReaction = if (anchorRowForReaction > 0L) {
                queryKeyIdByRowId(db, anchorRowForReaction)
            } else {
                keyId
            }
            var lastSentCmdReaction = ""
            fun emitCmdReaction(emoji: String, force: Boolean = false) {
                if (!force && emoji == lastSentCmdReaction) return
                lastSentCmdReaction = emoji
                val targetFm = resolveFMessageByRowOrKey(
                    db,
                    anchorRowForReaction,
                    anchorKeyForReaction,
                    chatJid
                ) ?: commandFm
                sendSafeReaction(targetFm, emoji)
            }

            val isAlbumBatch = mediaBatch.size > 1
            if (isAlbumBatch) {
                val albumMsg = "📦 Álbum detectado (${mediaBatch.size} mídias)! Criando figurinhas..."
                StickerBotConsole.emitFromXposed(Utils.application, albumMsg)
                if (fromMe) Utils.showToast(albumMsg, Toast.LENGTH_SHORT)
            }

            var successCount = 0
            var anySoundDelivered = false

            for ((idx, mediaPair) in mediaBatch.withIndex()) {
                try {
                    emitCmdReaction(albumStepReactionEmoji(idx + 1, isAlbumBatch))

                    if (idx > 0) {
                        Thread.sleep(350L)
                    }

                    val resolvedFile = mediaPair.visualFile?.takeIf { it.exists() }
                        ?: if (mediaPair.sourceRowId > 0L) {
                            resolveSingleRowMediaFile(
                                db,
                                mediaPair.sourceRowId,
                                mediaPair.visualType,
                                allowCdnDownload = true,
                                maxPollAttempts = 45
                            )
                        } else {
                            null
                        }

                    if (resolvedFile == null || !resolvedFile.exists() || isAudioOnly(resolvedFile, mediaPair.visualType)) {
                        StickerBotConsole.emitFromXposed(
                            Utils.application,
                            "Item ${idx + 1}/${mediaBatch.size}: mídia ainda não disponível."
                        )
                        continue
                    }

                    expandHeldMediaLocks(
                        heldLocks,
                        buildMediaLockTokens(files = listOf(resolvedFile))
                    )

                    val effIsGif = mediaPair.isGif ||
                        resolvedFile.extension.equals("gif", ignoreCase = true) ||
                        resolvedFile.parentFile?.name?.contains("Gif", ignoreCase = true) == true
                    val effIsVideo = mediaPair.isVideo || isVideoFile(resolvedFile) || effIsGif
                    val wantAudio = (cmd == BotCmd.SOUND_STICKER) && (
                        (effIsVideo && !effIsGif) || mediaPair.separateAudioFile != null
                        )
                    val parsedOpts = parseStickerOptions(rawText, wantAudio, effIsVideo)

                    val (ok, sentWithSound) = createAndDeliverSticker(
                        mediaFile = resolvedFile,
                        separateAudioFile = mediaPair.separateAudioFile,
                        isVideo = effIsVideo,
                        isGif = effIsGif,
                        withAudio = wantAudio,
                        options = parsedOpts,
                        chatRawJid = chatJid,
                        chatRowId = chatRowId,
                        db = db,
                        fromMe = fromMe,
                        fMessage = null,
                        commandKeyId = keyId,
                        suppressPerItemToast = isAlbumBatch && idx < mediaBatch.lastIndex,
                        manageReactionsInternally = false
                    )
                    if (ok) {
                        successCount++
                        if (sentWithSound) anySoundDelivered = true
                    }
                } catch (itemErr: Throwable) {
                    logDebug(itemErr)
                    StickerBotConsole.emitFromXposed(
                        Utils.application,
                        "Aviso no item ${idx + 1}/${mediaBatch.size}: ${itemErr.message}"
                    )
                }
            }

            val finalEmoji = when {
                successCount <= 0 -> "❌"
                anySoundDelivered -> "🔊"
                else -> "✅"
            }
            emitCmdReaction(finalEmoji, force = true)
        } catch (t: Throwable) {
            logDebug(t)
            StickerBotConsole.emitFromXposed(Utils.application, "Erro no bot: ${t.message}")
        } finally {
            releaseMediaLocks(heldLocks)
        }
    }

    /**
     * Returns `⏳` for single items and for album item #1, then `2️⃣`..`🔟` for album items #2..#10,
     * and returns to `⏳` for items #11+ as requested by the user.
     */
    private fun albumStepReactionEmoji(oneBasedIndex: Int, isAlbumBatch: Boolean): String {
        if (!isAlbumBatch || oneBasedIndex <= 1 || oneBasedIndex > 10) return "⏳"
        return when (oneBasedIndex) {
            2 -> "2\uFE0F\u20E3"
            3 -> "3\uFE0F\u20E3"
            4 -> "4\uFE0F\u20E3"
            5 -> "5\uFE0F\u20E3"
            6 -> "6\uFE0F\u20E3"
            7 -> "7\uFE0F\u20E3"
            8 -> "8\uFE0F\u20E3"
            9 -> "9\uFE0F\u20E3"
            10 -> "\uD83D\uDD1F"
            else -> "⏳"
        }
    }

    private fun peekQuotedTargetRowId(db: SQLiteDatabase, messageRowId: Long, messageType: Int): Long {
        if (!db.isOpen || messageRowId <= 0L) return -1L
        var quotedKey: String? = null
        val tries = if (messageType == 0) 5 else 2
        for (i in 1..tries) {
            runCatching {
                db.rawQuery(
                    "SELECT key_id FROM message_quoted WHERE message_row_id = ? LIMIT 1",
                    arrayOf(messageRowId.toString())
                ).use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) {
                        quotedKey = c.getString(0)?.takeIf { it.isNotBlank() }
                    }
                }
            }
            if (!quotedKey.isNullOrBlank()) break
            if (i < tries) Thread.sleep(150L)
        }
        val qk = quotedKey ?: return -1L
        return runCatching {
            db.rawQuery(
                "SELECT _id FROM message WHERE key_id = ? ORDER BY _id DESC LIMIT 1",
                arrayOf(qk)
            ).use { c ->
                if (c.moveToFirst()) c.getLong(0) else -1L
            }
        }.getOrDefault(-1L)
    }

    private fun sendSafeReaction(targetFm: FMessageWpp?, emoji: String) {
        if (targetFm == null) return
        val msgId = runCatching { targetFm.key.messageID }.getOrNull()
        if (msgId.isNullOrBlank()) return
        val msgObj = runCatching { targetFm.getObject() }.getOrNull() ?: return
        if (!runCatching { FMessageWpp.TYPE.isInstance(msgObj) }.getOrDefault(false)) return
        mainHandler.post {
            runCatching {
                WppCore.sendReaction(emoji, msgObj)
            }
        }
    }

    private fun queryKeyIdByRowId(db: SQLiteDatabase?, rowId: Long): String? {
        if (db == null || !db.isOpen || rowId <= 0L) return null
        return runCatching {
            db.rawQuery(
                "SELECT key_id FROM message WHERE _id = ? LIMIT 1",
                arrayOf(rowId.toString())
            ).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }

    private fun resolveFMessageByRowOrKey(
        db: SQLiteDatabase?,
        rowId: Long,
        fallbackKeyId: String?,
        chatRawJid: String?
    ): FMessageWpp? {
        // 1. Fast check in visible bound conversation items
        runCatching {
            synchronized(ConversationItemListener.listItems) {
                for (bound in ConversationItemListener.listItems.values) {
                    if ((rowId > 0L && bound.rowId == rowId) ||
                        (!fallbackKeyId.isNullOrBlank() && bound.messageId == fallbackKeyId)
                    ) {
                        return bound.message
                    }
                }
            }
        }

        // 2. Reconstruct Key from msgstore.db and lookup in WhatsApp's CachedMessageStore
        var keyId: String? = fallbackKeyId
        var fromMe = false
        var hasMeta = false
        if (db != null && db.isOpen && rowId > 0L) {
            runCatching {
                db.rawQuery(
                    "SELECT key_id, from_me FROM message WHERE _id = ? LIMIT 1",
                    arrayOf(rowId.toString())
                ).use { c ->
                    if (c.moveToFirst()) {
                        if (!c.isNull(0)) keyId = c.getString(0)
                        fromMe = c.getInt(1) == 1
                        hasMeta = true
                    }
                }
            }
        }
        val effectiveKeyId = keyId?.takeIf { it.isNotBlank() && !it.startsWith("row_") } ?: return null
        val jidStr = chatRawJid?.takeIf { it.isNotBlank() } ?: return null

        return runCatching {
            val jidObj = WppCore.createUserJid(jidStr) ?: return@runCatching null
            val userJid = FMessageWpp.UserJid(jidObj)
            if (hasMeta) {
                FMessageWpp.Key(effectiveKeyId, userJid, fromMe).fMessage
            } else {
                FMessageWpp.Key(effectiveKeyId, userJid, false).fMessage
                    ?: FMessageWpp.Key(effectiveKeyId, userJid, true).fMessage
            }
        }.getOrNull()
    }

    private fun createAndDeliverSticker(
        mediaFile: File,
        separateAudioFile: File?,
        isVideo: Boolean,
        isGif: Boolean,
        withAudio: Boolean,
        options: WebpStickerEncoder.StickerOptions,
        chatRawJid: String?,
        chatRowId: Long,
        db: SQLiteDatabase?,
        fromMe: Boolean,
        fMessage: FMessageWpp?,
        commandKeyId: String? = null,
        suppressPerItemToast: Boolean = false,
        manageReactionsInternally: Boolean = true
    ): Pair<Boolean, Boolean> {
        val app = Utils.application
        try {
            if (mediaFile.length() > MAX_INPUT_FILE_BYTES) {
                val msg = "Arquivo excede o limite de 64 MB (${mediaFile.length() / (1024 * 1024)} MB). Envie um trecho menor."
                StickerBotConsole.emitFromXposed(app, msg)
                if (fromMe) Utils.showToast(msg, Toast.LENGTH_LONG)
                if (manageReactionsInternally) sendSafeReaction(fMessage, "❌")
                return Pair(false, false)
            }

            if (manageReactionsInternally) {
                sendSafeReaction(fMessage, "⏳")
            }
            val modeLabel = when (options.fitMode) {
                WebpStickerEncoder.FitMode.CROP -> "cortar"
                WebpStickerEncoder.FitMode.CONTAIN -> "inteiro"
                WebpStickerEncoder.FitMode.STRETCH -> "esticar"
                WebpStickerEncoder.FitMode.CIRCLE -> "redondo"
            }

            val soundSwitchActive = isSoundEngineEnabled()
            val effectiveWithAudio = if (withAudio && !soundSwitchActive && !options.separateAudio) {
                val offMsg = "🔊 Figurinhas com Som estão desligadas no Painel do Bot do WA-NI-ULTRA. Ative 'Ativar Figurinhas com Som' para enviar com som embutido (enviando sem som)."
                StickerBotConsole.emitFromXposed(app, offMsg)
                if (fromMe) Utils.showToast(offMsg, Toast.LENGTH_LONG)
                false
            } else {
                withAudio
            }

            StickerBotConsole.emitFromXposed(
                app,
                "Criando figurinha (${if (isVideo && !options.stillFromVideo) "vídeo/GIF" else "imagem"}, modo=$modeLabel${if (effectiveWithAudio) " + áudio Opus embutido" else ""}) para ${chatRawJid ?: "chat"}..."
            )

            val workDir = File(app.cacheDir, "sticker_bot").apply { mkdirs() }
            val pack = getPackName()
            val author = getAuthorName()
            val visualOpts = options.copy(
                startMs = if (separateAudioFile != null) 0L else options.startMs
            )

            // 1. Encode WebP FIRST so we know the exact animation durationMs (Kaue's Golden Rule)
            val encoded = if (isVideo) {
                WebpStickerEncoder.createAnimatedSticker(
                    videoFile = mediaFile,
                    fullFrame = visualOpts.fitMode == WebpStickerEncoder.FitMode.CONTAIN,
                    packName = pack,
                    author = author,
                    options = visualOpts
                ) { msg ->
                    StickerBotConsole.emitFromXposed(app, msg)
                }
            } else {
                WebpStickerEncoder.createStaticSticker(
                    imageFile = mediaFile,
                    fullFrame = visualOpts.fitMode == WebpStickerEncoder.FitMode.CONTAIN,
                    packName = pack,
                    author = author,
                    options = visualOpts
                ) { msg ->
                    StickerBotConsole.emitFromXposed(app, msg)
                }
            }

            var opusFile: File? = null
            var finalWebpBytes = encoded.webpBytes

            // 2. Extract synchronized Ogg/Opus 48kHz audio (supports full 60s clips with adaptive 64/48/36 kbps VBR)
            if (effectiveWithAudio) {
                val audioSrc = separateAudioFile ?: mediaFile
                val isAnimatedSticker = encoded.isAnimated
                val maxAllowedAudioMs = WebpStickerEncoder.MAX_SOUND_LONG_ANIM_DURATION_MS
                var targetAudioMs = minOf(options.durationMs.coerceAtLeast(500L), maxAllowedAudioMs)
                if (isAnimatedSticker && encoded.durationMs > 250L && separateAudioFile == null) {
                    // Match exact video clip duration (up to 60s) for 1:1 A/V synchronization
                    targetAudioMs = minOf(targetAudioMs, encoded.durationMs.coerceAtLeast(300L))
                }
                val autoLoudest = separateAudioFile != null && options.startMs <= 0L

                StickerBotConsole.emitFromXposed(
                    app,
                    "Extraindo áudio Ogg/Opus 48kHz sincronizado (${targetAudioMs / 1000f}s${if (autoLoudest) ", trecho mais alto" else ""})..."
                )
                opusFile = AudioOpusConverter.convert(
                    filePath = audioSrc.absolutePath,
                    maxDurationUs = targetAudioMs * 1000L,
                    outputDir = workDir,
                    startUs = options.startMs * 1000L,
                    autoFindLoudest = autoLoudest
                )
                if (opusFile != null && opusFile.exists() && opusFile.length() > 0) {
                    val oggBytes = opusFile.readBytes()
                    val sha = MessageDigest.getInstance("SHA-256").digest(oggBytes)
                    val soundSha256Base64 = Base64.encodeToString(sha, Base64.NO_WRAP)
                    SoundStickerEngine.saveLocalStickerSound(soundSha256Base64, oggBytes)
                    finalWebpBytes = WebpStickerEncoder.tagSoundSticker(
                        finalWebpBytes,
                        oggBytes,
                        pack,
                        author
                    )
                    StickerBotConsole.emitFromXposed(
                        app,
                        "Áudio Ogg/Opus pronto: ${oggBytes.size / 1024} KB (${String.format(Locale.US, "%.1f", AudioOpusConverter.readOggOpusSeconds(oggBytes))}s · EXIF 🔊 gravado)"
                    )
                } else {
                    // Video has no audio stream or is silent: redirect automatically to silent animated sticker!
                    opusFile = null
                    val reason = AudioOpusConverter.lastError ?: "sem faixa de áudio"
                    StickerBotConsole.emitFromXposed(
                        app,
                        "🔇 Vídeo sem áudio detectado ($reason) — redirecionando automaticamente para figurinha sem som..."
                    )
                }
            }

            val tempStickerFile = File(
                workDir,
                "sticker_${System.currentTimeMillis()}.webp"
            ).apply {
                writeBytes(finalWebpBytes)
            }
            val sha256 = MessageDigest.getInstance("SHA-256").digest(finalWebpBytes)
            val plainHash = Base64.encodeToString(sha256, Base64.NO_WRAP)

            // Send sticker directly in chat without auto-cluttering WhatsApp Starred Stickers (Favorites)
            val deliveredOk = deliverMediaToChat(
                stickerFile = tempStickerFile,
                webpBytes = finalWebpBytes,
                plainHash = plainHash,
                isAnimated = encoded.isAnimated,
                durationMs = encoded.durationMs.coerceAtLeast(1000L),
                opusFile = opusFile,
                separateAudioMode = options.separateAudio,
                chatRawJid = chatRawJid,
                chatRowId = chatRowId,
                db = db ?: liveMsgStoreDb,
                commandKeyId = commandKeyId
            )

            val sentWithSound = effectiveWithAudio && opusFile != null
            if (deliveredOk) {
                if (manageReactionsInternally) {
                    sendSafeReaction(fMessage, if (sentWithSound) "🔊" else "✅")
                }
                if (fromMe && !suppressPerItemToast) {
                    Utils.showToast(
                        if (sentWithSound) "Figurinha com Som 🔊 enviada no chat!"
                        else "Figurinha enviada no chat!",
                        Toast.LENGTH_SHORT
                    )
                }
                return Pair(true, sentWithSound)
            } else {
                if (manageReactionsInternally) {
                    sendSafeReaction(fMessage, "❌")
                }
                return Pair(false, false)
            }
        } catch (t: Throwable) {
            logDebug(t)
            if (manageReactionsInternally) {
                sendSafeReaction(fMessage, "❌")
            }
            StickerBotConsole.emitFromXposed(app, "Falha ao criar figurinha: ${t.message}")
            if (fromMe) {
                Utils.showToast("Erro na figurinha: ${t.message}", Toast.LENGTH_LONG)
            }
            return Pair(false, false)
        }
    }

    /**
     * Saves the WebP sticker into `files/Stickers/<hash>.webp` (replacing only `/` with `-`)
     * and inserts its metadata into `stickers.db` (`starred_stickers`).
     */
    private fun saveToWhatsAppStarredStickers(webpBytes: ByteArray): Triple<Boolean, File?, String> {
        val sha256 = MessageDigest.getInstance("SHA-256").digest(webpBytes)
        val plainHash = Base64.encodeToString(sha256, Base64.NO_WRAP)
        return try {
            val dataDir = Utils.getAccountDataDir()
            val stickersDir = File(dataDir, "files/Stickers").apply { mkdirs() }
            // WhatsApp only replaces '/' with '-' in files/Stickers/<base64>.webp (keeps '+')
            val safeFileName = plainHash.replace('/', '-') + ".webp"
            val destFile = File(stickersDir, safeFileName)
            destFile.writeBytes(webpBytes)

            val stickersDbFile = File(dataDir, "databases/stickers.db")
            if (!stickersDbFile.exists()) return Triple(false, destFile, plainHash)

            val activeDb = liveStickersDb?.takeIf { it.isOpen && !it.isReadOnly }
            if (activeDb != null) {
                insertStarredRow(activeDb, plainHash, webpBytes.size)
            } else {
                SQLiteDatabase.openDatabase(
                    stickersDbFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
                ).use { sdb ->
                    insertStarredRow(sdb, plainHash, webpBytes.size)
                }
            }
            Triple(true, destFile, plainHash)
        } catch (t: Throwable) {
            logDebug("Starred sticker DB insert skipped", t)
            Triple(false, null, plainHash)
        }
    }

    private fun insertStarredRow(sdb: SQLiteDatabase, plainHash: String, fileSize: Int) {
        val now = System.currentTimeMillis()
        val columns = HashSet<String>()
        runCatching {
            sdb.rawQuery("PRAGMA table_info(starred_stickers)", null).use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                while (cursor.moveToNext() && nameIdx >= 0) {
                    cursor.getString(nameIdx)?.let(columns::add)
                }
            }
        }

        if (columns.isNotEmpty()) {
            val cv = ContentValues().apply {
                if ("plaintext_hash" in columns) put("plaintext_hash", plainHash)
                if ("timestamp" in columns) put("timestamp", now)
                if ("mimetype" in columns) put("mimetype", "image/webp")
                if ("file_size" in columns) put("file_size", fileSize)
                if ("width" in columns) put("width", 512)
                if ("height" in columns) put("height", 512)
                if ("is_first_party" in columns) put("is_first_party", 0)
                if ("is_avatar" in columns) put("is_avatar", 0)
                if ("is_fun_sticker" in columns) put("is_fun_sticker", 0)
                if ("is_lottie" in columns) put("is_lottie", 0)
                if ("premium" in columns) put("premium", 0)
            }
            val row = sdb.insertWithOnConflict(
                "starred_stickers",
                null,
                cv,
                SQLiteDatabase.CONFLICT_REPLACE
            )
            if (row > 0L) return
        }

        val exactSql = "INSERT OR REPLACE INTO starred_stickers " +
            "(plaintext_hash, timestamp, url, enc_hash, direct_path, mimetype, media_key, " +
            "file_size, width, height, is_first_party, is_avatar, is_fun_sticker, is_lottie, premium) " +
            "VALUES (?, ?, NULL, NULL, NULL, 'image/webp', NULL, ?, 512, 512, 0, 0, 0, 0, 0)"
        sdb.execSQL(exactSql, arrayOf<Any>(plainHash, now, fileSize))
    }

    /**
     * Sends the generated WebP sticker and (when [opusFile] is present):
     * - By default, uploads [opusFile] via WhatsApp's own MMS uploader and wraps the outgoing
     *   `E2E$Message` into `134 -> 1 -> 26 (StickerMessage) -> 26 (AudioMessage)` (exact port of
     *   `whatsapp-figurinhas-com-som/src/sound-sticker.ts`) so recipients receive a single native
     *   Sound Sticker with the `🔊` icon, while `SoundStickerEngine`'s local player plays it on
     *   tap on the sender's own phone!
     * - If `separateAudioMode` (`/figsom separado`) is requested or protobuf wrapping falls back on
     *   a remote chat, dispatches the synchronized 48 kHz Opus voice note right below the sticker.
     */
    private fun requestWakeViaHookProvider(app: Context, force: Boolean = false): Pair<Boolean, Boolean> {
        return runCatching {
            val bundle = app.contentResolver.call(
                Uri.parse("content://${BuildConfig.APPLICATION_ID}.hookprovider"),
                "wakeSoundBot",
                if (force) "force" else "paired_only",
                null
            )
            if (bundle != null) {
                val hasSaved = bundle.getBoolean("hasSavedSession", false)
                val started = bundle.getBoolean("started", false)
                Pair(hasSaved, started)
            } else {
                app.sendBroadcast(
                    Intent(WAFReceiver.ACTION_WAKE_SOUNDBOT)
                        .setPackage(BuildConfig.APPLICATION_ID)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                )
                Pair(true, true)
            }
        }.getOrElse {
            runCatching {
                app.sendBroadcast(
                    Intent(WAFReceiver.ACTION_WAKE_SOUNDBOT)
                        .setPackage(BuildConfig.APPLICATION_ID)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                )
            }
            Pair(false, false)
        }
    }

    private fun wakeBotEngineInBackground(app: Context) {
        Thread({
            runCatching {
                if (SoundBotClient.getStatus(350) == null) {
                    requestWakeViaHookProvider(app, force = false)
                }
            }
        }, "WaeBotWake").apply { isDaemon = true }.start()
    }

    private fun ensureBotEngineAwake(app: Context): Pair<Boolean, SoundBotClient.StatusResult?> {
        var st = SoundBotClient.getStatus(400)
        var hasSaved = st != null && st.state != "waiting_pair" && st.state != "logged_out"
        if (st == null) {
            val (savedOnDisk, started) = requestWakeViaHookProvider(app, force = false)
            hasSaved = savedOnDisk
            if (!savedOnDisk && !started) {
                return Pair(false, null)
            }
            StickerBotConsole.emitFromXposed(app, "Acordando motor sob demanda (hiberna sozinho após o envio)...")
            for (waitStep in 1..60) {
                Thread.sleep(150L)
                st = SoundBotClient.getStatus(400)
                if (st != null && st.state != "starting") break
            }
        }
        if (st != null && (st.state == "connecting" || st.state == "hibernating" || st.state == "starting")) {
            SoundBotClient.pokeNetwork()
            for (waitStep in 1..50) {
                Thread.sleep(150L)
                st = SoundBotClient.getStatus(400)
                if (st?.state == "connected" || st?.state == "waiting_pair" || st?.state == "logged_out") break
            }
        }
        if (st?.state == "connected") hasSaved = true
        return Pair(hasSaved, st)
    }

    private fun deliverMediaToChat(
        stickerFile: File,
        webpBytes: ByteArray,
        plainHash: String,
        isAnimated: Boolean,
        durationMs: Long,
        opusFile: File?,
        separateAudioMode: Boolean,
        chatRawJid: String?,
        chatRowId: Long,
        db: SQLiteDatabase?,
        commandKeyId: String? = null
    ): Boolean {
        val app = Utils.application
        if (chatRawJid.isNullOrBlank()) return false

        val hasAudio = opusFile != null && opusFile.exists() && opusFile.length() > 0
        val myRawJid = WppCore.getMyUserJid()?.let { it.phoneRawString ?: it.userRawString }
        val myLidRaw = WppCore.getMyUserJid()?.userRawString
        val isSelfChat = (!myRawJid.isNullOrBlank() && chatRawJid.substringBefore('@') == myRawJid.substringBefore('@')) ||
            (!myLidRaw.isNullOrBlank() && chatRawJid.substringBefore('@') == myLidRaw.substringBefore('@'))

        val opusBytes = if (hasAudio) opusFile!!.readBytes() else null
        if (opusBytes != null && opusBytes.isNotEmpty()) {
            val sha = MessageDigest.getInstance("SHA-256").digest(opusBytes)
            val shaB64 = Base64.encodeToString(sha, Base64.NO_WRAP)
            SoundStickerEngine.saveLocalStickerSound(shaB64, opusBytes, plainHash)
        }

        // Path A: /figsom | /ss — Exclusive Video with Embedded Sound 🔊 (via Web/Baileys engine)
        if (hasAudio && opusBytes != null) {
            val (hasPairedSession, st) = ensureBotEngineAwake(app)
            if (!hasPairedSession && (st == null || st.state == "waiting_pair" || st.state == "logged_out")) {
                val pairMsg = "🔊 Conecte uma única vez no WA-NI-ULTRA › Painel do Bot (código de 8 dígitos) para enviar figurinhas com som!"
                StickerBotConsole.emitFromXposed(app, pairMsg)
                Utils.showToast(pairMsg, Toast.LENGTH_LONG)
                return false
            }
            StickerBotConsole.emitFromXposed(app, "Enviando Figurinha com Som 🔊 pelo motor sob demanda...")
            val sendRes = SoundBotClient.sendSoundSticker(
                chatJid = chatRawJid,
                isSelfChat = isSelfChat,
                keyId = commandKeyId,
                webpBytes = webpBytes,
                opusBytes = opusBytes,
                durationMs = durationMs,
                isAnimated = isAnimated,
                packName = getPackName(),
                author = getAuthorName()
            )
            if (sendRes.ok) {
                StickerBotConsole.emitFromXposed(
                    app,
                    "Figurinha com Som 🔊 entregue no WhatsApp! (Motor voltará a hibernar após 4 min sem uso)"
                )
                return true
            } else {
                StickerBotConsole.emitFromXposed(app, "Erro no envio (/figsom | /ss): ${sendRes.error}")
                Utils.showToast(sendRes.error, Toast.LENGTH_LONG)
                return false
            }
        }

        // Path B: /fig | /s — Static Image, Silent Video, GIF, or Album item (without sound)
        // Always prioritize Baileys on-demand engine FIRST when paired: 100% crash-proof on WhatsApp 2.26.48+
        // (avoids WhatsApp HandlerThread ClassCastException: PhoneUserJid cannot be cast to X.7LP in native reflection),
        // handles 30+ item albums cleanly, and hibernates automatically after 4 min idle.
        val (hasPairedSession, st) = ensureBotEngineAwake(app)
        if (hasPairedSession || st?.state == "connected") {
            StickerBotConsole.emitFromXposed(app, "Enviando Figurinha (${if (isAnimated) "animada" else "estática"}) pelo motor sob demanda...")
            val plainRes = SoundBotClient.sendPlainSticker(
                chatJid = chatRawJid,
                isSelfChat = isSelfChat,
                keyId = commandKeyId,
                webpBytes = webpBytes,
                isAnimated = isAnimated,
                packName = getPackName(),
                author = getAuthorName()
            )
            if (plainRes.ok) {
                StickerBotConsole.emitFromXposed(
                    app,
                    "Figurinha enviada no WhatsApp! (Motor voltará a hibernar após 4 min sem uso)"
                )
                return true
            }
        }

        // Fallback to native WhatsApp sender ONLY if Baileys is not paired (and only via safe nativeStickerSender)
        val targetJid = WppCore.createUserJid(chatRawJid)
        if (targetJid != null && !hasPairedSession) {
            val activeDb = db ?: liveMsgStoreDb
            val effectiveChatRowId = if (chatRowId > 0L) chatRowId else resolveChatRowIdByJid(activeDb, chatRawJid)
            val (nativeSent, _) = sendStickerBubble(
                targetJid = targetJid,
                stickerFile = stickerFile,
                webpBytes = webpBytes,
                plainHash = plainHash,
                isAnimated = isAnimated,
                activeDb = activeDb,
                effectiveChatRowId = effectiveChatRowId
            )
            if (nativeSent) {
                StickerBotConsole.emitFromXposed(app, "Figurinha enviada nativamente no WhatsApp!")
                return true
            }
        }

        val fallbackErr = "Conecte o bot no WA-NI-ULTRA › Painel do Bot (código de 8 dígitos) para envio 100% estável."
        StickerBotConsole.emitFromXposed(app, fallbackErr)
        Utils.showToast(fallbackErr, Toast.LENGTH_LONG)
        return false
    }

    private fun sendStickerBubble(
        targetJid: Any,
        stickerFile: File,
        webpBytes: ByteArray,
        plainHash: String,
        isAnimated: Boolean,
        activeDb: SQLiteDatabase?,
        effectiveChatRowId: Long
    ): Pair<Boolean, Long> {
        val stagedStickerFile = runCatching {
            val stickersDir = File(Utils.getAccountDataDir(), "files/Stickers").apply { mkdirs() }
            File(stickersDir, plainHash.replace('/', '-') + ".webp").apply {
                writeBytes(webpBytes)
            }
        }.getOrDefault(stickerFile)

        val globalMaxBefore = queryGlobalMaxMessageId(activeDb)
        val chatMaxBefore = queryMaxMessageId(activeDb, effectiveChatRowId)

        fun pollInsertedRowId(maxWaitSteps: Int, stepSleepMs: Long): Long {
            if (activeDb == null || !activeDb.isOpen) return -1L
            for (step in 1..maxWaitSteps) {
                Thread.sleep(stepSleepMs)
                if (effectiveChatRowId > 0L) {
                    val chatNow = queryMaxMessageId(activeDb, effectiveChatRowId)
                    if (chatNow > chatMaxBefore && chatMaxBefore >= 0L) return chatNow
                }
                val globalNow = queryGlobalMaxMessageId(activeDb)
                if (globalNow > globalMaxBefore && globalMaxBefore >= 0L) return globalNow
            }
            return -1L
        }

        // 1. Prefer Native StickerSender FIRST so animated WebP NEVER turns into a muted video bubble!
        val invokedNative = invokeNativeStickerSender(
            targetJid = targetJid,
            stickerFile = stagedStickerFile,
            plainHash = plainHash,
            fileSize = webpBytes.size,
            isAnimated = isAnimated
        )
        var newRowId = if (invokedNative) pollInsertedRowId(maxWaitSteps = 12, stepSleepMs = 160L) else -1L
        var stickerSent = newRowId > 0L

        // 1b. If LID-migrated chat (e.g. @nicolas_cdn self-chat), also try LID JID if PhoneJid didn't insert
        if (!stickerSent) {
            val lidJid = WppCore.getUserJidFromPhoneJid(targetJid)
            if (lidJid != null && lidJid !== targetJid) {
                val invokedNativeLid = invokeNativeStickerSender(
                    targetJid = lidJid,
                    stickerFile = stagedStickerFile,
                    plainHash = plainHash,
                    fileSize = webpBytes.size,
                    isAnimated = isAnimated
                )
                if (invokedNativeLid) {
                    newRowId = pollInsertedRowId(maxWaitSteps = 10, stepSleepMs = 160L)
                    stickerSent = newRowId > 0L
                }
            }
        }

        // 2. Fallback to MediaTypeSender (executes returned X.1ZC WaAsyncTask + verifies real SQLite insertion!)
        if (!stickerSent) {
            val invokedMedia = invokeMediaTypeSender(
                targetJid = targetJid,
                mediaFile = stagedStickerFile,
                mediaType = MEDIA_TYPE_STICKER,
                sourceType = 0,
                isVoiceNote = false
            )
            if (invokedMedia) {
                newRowId = pollInsertedRowId(maxWaitSteps = 16, stepSleepMs = 180L)
                stickerSent = newRowId > 0L
            }
        }

        if (!stickerSent) {
            val lidJid = WppCore.getUserJidFromPhoneJid(targetJid)
            if (lidJid != null && lidJid !== targetJid) {
                val invokedMediaLid = invokeMediaTypeSender(
                    targetJid = lidJid,
                    mediaFile = stagedStickerFile,
                    mediaType = MEDIA_TYPE_STICKER,
                    sourceType = 0,
                    isVoiceNote = false
                )
                if (invokedMediaLid) {
                    newRowId = pollInsertedRowId(maxWaitSteps = 14, stepSleepMs = 180L)
                    stickerSent = newRowId > 0L
                }
            }
        }

        if (!stickerSent) {
            StickerBotConsole.emitFromXposed(
                Utils.application,
                "Diagnóstico envio: nenhuma linha inserida no msgstore (sMethods=${stickerSenderMethods.size}, mMethod=${mediaTypeMethod?.declaringClass?.simpleName}.${mediaTypeMethod?.name}->${mediaTypeMethod?.returnType?.simpleName}, taskRunner=${mediaTaskRunnerMethod?.name ?: "auto"})."
            )
        }

        return Pair(stickerSent, newRowId)
    }

    private fun queryMediaFileHashByRowId(db: SQLiteDatabase?, rowId: Long): String? {
        if (db == null || !db.isOpen || rowId <= 0L) return null
        return runCatching {
            db.rawQuery(
                "SELECT file_hash FROM message_media WHERE message_row_id = ? LIMIT 1",
                arrayOf(rowId.toString())
            ).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }

    private fun refreshVisibleConversationList() {
        mainHandler.postDelayed({
            runCatching {
                val adapter = ConversationItemListener.adapter ?: return@runCatching
                adapter.javaClass.methods.firstOrNull {
                    it.name == "notifyDataSetChanged" && it.parameterCount == 0
                }?.invoke(adapter)
            }
        }, 280L)
    }

    private fun extractGenericElementClass(genericType: java.lang.reflect.Type?): Class<*>? {
        val pt = genericType as? java.lang.reflect.ParameterizedType ?: return null
        val arg = pt.actualTypeArguments.firstOrNull() ?: return null
        return when (arg) {
            is Class<*> -> arg
            is java.lang.reflect.WildcardType -> arg.upperBounds.firstOrNull() as? Class<*>
            else -> null
        }
    }

    /**
     * Executes the `WaAsyncTask` (`X.1ZC`) returned by `loadMediaTypeMethod` (`X.0eo.A03`) in WhatsApp 2.26.47+
     * via WhatsApp's own `WaWorkers` task-runner AND direct `android.os.AsyncTask.executeOnExecutor` fallback!
     */
    private fun executeReturnedMediaTask(taskObj: Any?): Boolean {
        if (taskObj == null || taskObj is Boolean || taskObj is Number || taskObj is String || taskObj is Collection<*>) {
            return false
        }
        var executed = false

        // 1. Official WaWorkers runner method from MessageReplyActivity.onActivityResult
        val runner = mediaTaskRunnerMethod
        if (runner != null && runner.parameterTypes.isNotEmpty() && runner.parameterTypes[0].isInstance(taskObj)) {
            runCatching {
                val runnerReceiver = if (Modifier.isStatic(runner.modifiers)) {
                    null
                } else {
                    resolveInstanceForClass(runner.declaringClass, mediaTaskRunnerInstance)?.also {
                        mediaTaskRunnerInstance = it
                    }
                }
                if (Modifier.isStatic(runner.modifiers) || runnerReceiver != null) {
                    val rParams = runner.parameterTypes
                    val rArgs = Array<Any?>(rParams.size) { idx ->
                        val pt = rParams[idx]
                        when {
                            idx == 0 -> taskObj
                            pt.isArray -> java.lang.reflect.Array.newInstance(pt.componentType!!, 0)
                            pt == Boolean::class.javaPrimitiveType || pt == Boolean::class.javaObjectType -> false
                            pt == Int::class.javaPrimitiveType || pt == Int::class.javaObjectType -> 0
                            else -> ReflectionUtils.getDefaultValue(pt)
                        }
                    }
                    runner.invoke(runnerReceiver, *rArgs)
                    executed = true
                }
            }
        }

        // 2. Direct android.os.AsyncTask field inside WaAsyncTask (`X.1ZC`) if still PENDING!
        runCatching {
            val asyncTask: android.os.AsyncTask<*, *, *>? = if (taskObj is android.os.AsyncTask<*, *, *>) {
                taskObj
            } else {
                var foundTask: android.os.AsyncTask<*, *, *>? = null
                var c: Class<*>? = taskObj.javaClass
                while (c != null && c != Any::class.java && foundTask == null) {
                    for (f in c.declaredFields) {
                        if (Modifier.isStatic(f.modifiers)) continue
                        if (android.os.AsyncTask::class.java.isAssignableFrom(f.type)) {
                            f.isAccessible = true
                            foundTask = f.get(taskObj) as? android.os.AsyncTask<*, *, *>
                            if (foundTask != null) break
                        }
                    }
                    c = c.superclass
                }
                foundTask
            }

            if (asyncTask != null && asyncTask.status == android.os.AsyncTask.Status.PENDING) {
                @Suppress("DEPRECATION")
                val execMethod = android.os.AsyncTask::class.java.getMethod(
                    "executeOnExecutor",
                    java.util.concurrent.Executor::class.java,
                    Array<Any>::class.java
                )
                @Suppress("DEPRECATION")
                execMethod.invoke(asyncTask, android.os.AsyncTask.THREAD_POOL_EXECUTOR, emptyArray<Any>())
                executed = true
            }
        }

        // 3. Direct Runnable fallback
        if (!executed && taskObj is Runnable) {
            Thread(taskObj, "WaeMediaTask").apply { isDaemon = true }.start()
            executed = true
        }

        return executed
    }

    private fun invokeMediaTypeSender(
        targetJid: Any,
        mediaFile: File,
        mediaType: Int,
        sourceType: Int,
        isVoiceNote: Boolean
    ): Boolean {
        val method = mediaTypeMethod ?: runCatching {
            Unobfuscator.loadMediaTypeMethod(classLoader).also {
                it.isAccessible = true
                mediaTypeMethod = it
            }
        }.getOrNull() ?: return false

        val receiver = if (Modifier.isStatic(method.modifiers)) {
            null
        } else {
            resolveInstanceForClass(method.declaringClass, mediaSenderInstance)?.also {
                mediaSenderInstance = it
            } ?: return false
        }

        val mediaUri = Uri.fromFile(mediaFile)
        val paramTypes = method.parameterTypes
        val genericTypes = runCatching { method.genericParameterTypes }.getOrNull()
        val listIndices = paramTypes.indices.filter { List::class.java.isAssignableFrom(paramTypes[it]) }

        // Determine exact List<Jid> slot via generic ParameterizedType if preserved, else test both [last, first]
        val explicitJidListIdx = listIndices.firstOrNull { idx ->
            val elem = extractGenericElementClass(genericTypes?.getOrNull(idx))
            elem != null && FMessageWpp.UserJid.TYPE_JID.isAssignableFrom(elem)
        }
        val candidateJidListSlots = when {
            explicitJidListIdx != null -> listOf(explicitJidListIdx)
            listIndices.size >= 2 -> listOf(listIndices.last(), listIndices.first())
            listIndices.size == 1 -> listOf(listIndices.first())
            else -> listOf(-1)
        }

        val activeDb = liveMsgStoreDb
        val globalBefore = queryGlobalMaxMessageId(activeDb)
        val currentAct = WppCore.getCurrentConversation() ?: WppCore.getCurrentActivity()
        val app = Utils.application
        val isStickerDispatch = !isVoiceNote && mediaType == MEDIA_TYPE_STICKER
        var anyCallSucceeded = false

        for ((planIdx, jidListSlot) in candidateJidListSlots.withIndex()) {
            val callArgs = arrayOfNulls<Any>(paramTypes.size)
            val createdStructs = ArrayList<Any>(4)
            var intOrder = 0

            for (i in paramTypes.indices) {
                val pType = paramTypes[i]
                val mustBeNonNull = i in mediaSenderRequiredNonNullIndices
                callArgs[i] = when {
                    List::class.java.isAssignableFrom(pType) -> {
                        val elem = extractGenericElementClass(genericTypes?.getOrNull(i))
                        when {
                            i == jidListSlot -> ArrayList(Collections.singletonList(targetJid))
                            elem == Uri::class.java -> ArrayList(Collections.singletonList(mediaUri))
                            mustBeNonNull -> ArrayList<Any>()
                            else -> ArrayList<Any>()
                        }
                    }

                    Collection::class.java.isAssignableFrom(pType) ->
                        ArrayList(Collections.singletonList(targetJid))

                    FMessageWpp.UserJid.TYPE_JID.isAssignableFrom(pType) ->
                        targetJid

                    pType == Uri::class.java ->
                        mediaUri

                    pType == File::class.java ->
                        mediaFile

                    pType == Int::class.javaPrimitiveType -> {
                        val v = when (intOrder) {
                            0 -> mediaType
                            1 -> sourceType
                            else -> 0
                        }
                        intOrder++
                        v
                    }

                    pType == Int::class.javaObjectType -> {
                        if (paramTypes.count { it == Int::class.javaPrimitiveType } < 2) {
                            val v = when (intOrder) {
                                0 -> mediaType
                                1 -> sourceType
                                else -> if (mustBeNonNull) 0 else null
                            }
                            intOrder++
                            v
                        } else if (mustBeNonNull) {
                            0
                        } else {
                            null
                        }
                    }

                    pType == Boolean::class.javaPrimitiveType ->
                        false

                    pType == Boolean::class.javaObjectType ->
                        if (mustBeNonNull) false else null

                    pType == Long::class.javaPrimitiveType ->
                        0L

                    pType == Long::class.javaObjectType ->
                        if (mustBeNonNull) 0L else null

                    pType == String::class.java ->
                        if (mustBeNonNull) "" else null

                    currentAct != null && pType.isInstance(currentAct) ->
                        currentAct

                    pType.isInstance(app) ->
                        app

                    !pType.isPrimitive && !pType.isInterface &&
                        !pType.name.startsWith("java.") && !pType.name.startsWith("android.") &&
                        isMediaDataParameter(pType) -> {
                        val actualClass = concreteMediaDataClass?.takeIf { pType.isAssignableFrom(it) } ?: pType
                        createMediaDataObject(actualClass, mediaFile, mediaType)?.also { createdStructs.add(it) }
                    }

                    pType.isInterface -> {
                        createSafeInterfaceProxy(pType)
                    }

                    android.app.Activity::class.java.isAssignableFrom(pType) -> {
                        resolveInstanceForClass(pType, currentAct)
                    }

                    mustBeNonNull || isOptionsValueStruct(pType) -> {
                        instantiateObjectSmart(pType)?.also { createdStructs.add(it) }
                    }

                    else -> ReflectionUtils.getDefaultValue(pType)
                }
            }

            val latch = CountDownLatch(1)
            var invokedOk = false
            mainHandler.post {
                try {
                    if (isVoiceNote) sendingBotVoiceNote.set(true)
                    if (isStickerDispatch) sendingBotSticker.set(true)

                    var lastFailure: Throwable? = null
                    for (attempt in 1..8) {
                        try {
                            val res = method.invoke(receiver, *callArgs)
                            if (res != null) {
                                executeReturnedMediaTask(res)
                                if (isVoiceNote) {
                                    applyVoiceNoteOrigin(res)
                                }
                            }
                            invokedOk = true
                            lastFailure = null
                            break
                        } catch (invErr: Throwable) {
                            val cause = invErr.cause ?: invErr
                            lastFailure = cause
                            if (cause is NullPointerException && healNullArgAndRetry(
                                    npe = cause,
                                    paramTypes = paramTypes,
                                    callArgs = callArgs,
                                    createdStructs = createdStructs,
                                    requiredIndices = mediaSenderRequiredNonNullIndices
                                )
                            ) {
                                continue
                            }
                            break
                        }
                    }

                    if (!invokedOk && lastFailure != null && planIdx == candidateJidListSlots.lastIndex) {
                        logDebug("invokeMediaTypeSender failed (${method.name})", lastFailure)
                        StickerBotConsole.emitFromXposed(
                            app,
                            "Aviso sender (${if (isVoiceNote) "áudio" else "sticker"}): ${lastFailure.javaClass.simpleName}: ${lastFailure.message}"
                        )
                    }
                } finally {
                    if (isVoiceNote) sendingBotVoiceNote.set(false)
                    if (isStickerDispatch) sendingBotSticker.set(false)
                    latch.countDown()
                }
            }
            latch.await(6L, TimeUnit.SECONDS)

            if (invokedOk) {
                anyCallSucceeded = true
                if (candidateJidListSlots.size == 1 || activeDb == null || !activeDb.isOpen) {
                    return true
                }
                // Wait up to 900ms to see if this List<Jid> slot inserted into msgstore; if so, stop immediately!
                for (w in 1..6) {
                    Thread.sleep(150L)
                    if (queryGlobalMaxMessageId(activeDb) > globalBefore) {
                        return true
                    }
                }
            }
        }
        return anyCallSucceeded
    }

    private fun invokeNativeStickerSender(
        targetJid: Any,
        stickerFile: File,
        plainHash: String,
        fileSize: Int,
        isAnimated: Boolean
    ): Boolean {
        val sClass = stickerModelClass ?: runCatching {
            Unobfuscator.loadStickerModelClass(classLoader)?.also {
                stickerModelClass = it
                stickerFieldMap = runCatching { Unobfuscator.getAllMapFields(it) }.getOrNull().orEmpty()
            }
        }.getOrNull() ?: return false

        val methods = stickerSenderMethods.ifEmpty {
            runCatching { Unobfuscator.loadStickerSenderMethods(classLoader).toList() }
                .getOrDefault(emptyList())
                .also { stickerSenderMethods = it }
        }
        if (methods.isEmpty()) return false

        val stickerObj = instantiateObjectSmart(sClass) ?: return false
        populateStickerModel(stickerObj, stickerFile, plainHash, fileSize, isAnimated)
        val currentAct = WppCore.getCurrentConversation() ?: WppCore.getCurrentActivity()
        val app = Utils.application
        val activeDb = liveMsgStoreDb
        val globalBefore = queryGlobalMaxMessageId(activeDb)

        for (sMethod in methods) {
            try {
                sMethod.isAccessible = true
                val receiver = if (Modifier.isStatic(sMethod.modifiers)) {
                    null
                } else {
                    resolveInstanceForClass(
                        sMethod.declaringClass,
                        stickerSenderInstances[sMethod.declaringClass]
                    )?.also {
                        stickerSenderInstances[sMethod.declaringClass] = it
                    } ?: continue
                }

                val requiredSet = stickerSenderRequiredNonNullIndices.computeIfAbsent(sMethod) {
                    ConcurrentHashMap.newKeySet()
                }
                val paramTypes = sMethod.parameterTypes
                val genericTypes = runCatching { sMethod.genericParameterTypes }.getOrNull()
                val hasDirectStickerParam = paramTypes.any { it == sClass || it.isAssignableFrom(sClass) && it != Any::class.java }
                val callArgs = arrayOfNulls<Any>(paramTypes.size)
                val createdStructs = ArrayList<Any>(4).apply { add(stickerObj) }
                var rawListOrder = 0

                for (i in paramTypes.indices) {
                    val pType = paramTypes[i]
                    val mustBeNonNull = i in requiredSet
                    callArgs[i] = when {
                        pType == sClass || (pType != Any::class.java && pType.isAssignableFrom(sClass)) -> stickerObj
                        List::class.java.isAssignableFrom(pType) || Collection::class.java.isAssignableFrom(pType) -> {
                            val elem = extractGenericElementClass(genericTypes?.getOrNull(i))
                            when {
                                elem != null && (elem == sClass || elem.isAssignableFrom(sClass)) ->
                                    ArrayList(Collections.singletonList(stickerObj))
                                elem != null && FMessageWpp.UserJid.TYPE_JID.isAssignableFrom(elem) ->
                                    ArrayList(Collections.singletonList(targetJid))
                                !hasDirectStickerParam && rawListOrder == 0 -> {
                                    rawListOrder++
                                    ArrayList(Collections.singletonList(stickerObj))
                                }
                                rawListOrder <= 1 -> {
                                    rawListOrder++
                                    ArrayList(Collections.singletonList(targetJid))
                                }
                                else -> ArrayList<Any>()
                            }
                        }
                        FMessageWpp.UserJid.TYPE_JID.isAssignableFrom(pType) -> targetJid
                        pType == Int::class.javaPrimitiveType -> 0
                        pType == Int::class.javaObjectType -> if (mustBeNonNull) 0 else null
                        pType == Long::class.javaPrimitiveType -> 0L
                        pType == Long::class.javaObjectType -> if (mustBeNonNull) 0L else null
                        pType == Boolean::class.javaPrimitiveType -> false
                        pType == Boolean::class.javaObjectType -> if (mustBeNonNull) false else null
                        pType == String::class.java -> if (mustBeNonNull) "" else null
                        currentAct != null && pType.isInstance(currentAct) -> currentAct
                        pType.isInstance(app) -> app
                        pType.isEnum -> pType.enumConstants?.firstOrNull()
                        pType.isInterface -> createSafeInterfaceProxy(pType)
                        mustBeNonNull || isOptionsValueStruct(pType) ->
                            instantiateObjectSmart(pType)?.also { createdStructs.add(it) }
                        else -> ReflectionUtils.getDefaultValue(pType)
                    }
                }

                val latch = CountDownLatch(1)
                var invokedOk = false
                mainHandler.post {
                    try {
                        for (attempt in 1..6) {
                            try {
                                val sRes = sMethod.invoke(receiver, *callArgs)
                                if (sRes != null) {
                                    executeReturnedMediaTask(sRes)
                                }
                                invokedOk = true
                                break
                            } catch (invErr: Throwable) {
                                val cause = invErr.cause ?: invErr
                                if (cause is NullPointerException && healNullArgAndRetry(
                                        npe = cause,
                                        paramTypes = paramTypes,
                                        callArgs = callArgs,
                                        createdStructs = createdStructs,
                                        requiredIndices = requiredSet
                                    )
                                ) {
                                    continue
                                }
                                logDebug("invokeNativeStickerSender (${sMethod.declaringClass.name}.${sMethod.name}) failed", cause)
                                break
                            }
                        }
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(4L, TimeUnit.SECONDS)
                if (invokedOk) {
                    if (activeDb == null || !activeDb.isOpen) return true
                    for (w in 1..5) {
                        Thread.sleep(140L)
                        if (queryGlobalMaxMessageId(activeDb) > globalBefore) {
                            return true
                        }
                    }
                }
            } catch (t: Throwable) {
                logDebug(t)
            }
        }
        return false
    }

    private fun populateStickerModel(
        stickerObj: Any,
        stickerFile: File,
        plainHash: String,
        fileSize: Int,
        isAnimated: Boolean
    ) {
        val clazz = stickerObj.javaClass
        if (stickerFieldMap.isNotEmpty()) {
            for ((name, field) in stickerFieldMap) {
                field.isAccessible = true
                val lower = name.lowercase(Locale.ROOT)
                runCatching {
                    when {
                        field.type == String::class.java && (lower.contains("path") || (lower.contains("file") && !lower.contains("hash") && !lower.contains("size"))) ->
                            field.set(stickerObj, stickerFile.absolutePath)
                        field.type == String::class.java && lower.contains("hash") && !lower.contains("enc") && !lower.contains("image") ->
                            field.set(stickerObj, plainHash)
                        field.type == String::class.java && lower.contains("mime") ->
                            field.set(stickerObj, "image/webp")
                        field.type == Int::class.javaPrimitiveType && (lower.contains("width") || lower.contains("height")) ->
                            field.setInt(stickerObj, 512)
                        field.type == Int::class.javaPrimitiveType && lower.contains("size") ->
                            field.setInt(stickerObj, fileSize)
                        field.type == Long::class.javaPrimitiveType && lower.contains("size") ->
                            field.setLong(stickerObj, fileSize.toLong())
                        field.type == Boolean::class.javaPrimitiveType && lower.contains("anim") ->
                            field.setBoolean(stickerObj, isAnimated)
                    }
                }
            }
        }
        ReflectionUtils.getFieldByExtendType(clazz, File::class.java)?.apply {
            isAccessible = true
            runCatching { set(stickerObj, stickerFile) }
        }
        ReflectionUtils.getFieldByExtendType(clazz, Uri::class.java)?.apply {
            isAccessible = true
            runCatching { set(stickerObj, Uri.fromFile(stickerFile)) }
        }
    }

    private fun isMediaDataParameter(pType: Class<*>): Boolean {
        val concrete = concreteMediaDataClass
        if (concrete != null && pType != Any::class.java && pType.isAssignableFrom(concrete)) {
            return true
        }
        return ReflectionUtils.findFieldUsingFilterIfExists(pType) {
            it.type == File::class.java
        } != null
    }

    private fun createMediaDataObject(
        mediaDataClass: Class<*>,
        mediaFile: File,
        mediaType: Int
    ): Any? {
        val obj = instantiateObjectSmart(mediaDataClass) ?: return null
        ReflectionUtils.findFieldUsingFilterIfExists(mediaDataClass) {
            it.type == File::class.java
        }?.apply {
            isAccessible = true
            runCatching { set(obj, mediaFile) }
        }
        runCatching {
            val fields = Unobfuscator.getAllMapFields(mediaDataClass)
            fields["fileSize"]?.apply {
                isAccessible = true
                if (type == Long::class.javaPrimitiveType) setLong(obj, mediaFile.length())
            }
            if (mediaType == MEDIA_TYPE_STICKER) {
                fields["width"]?.apply {
                    isAccessible = true
                    if (type == Int::class.javaPrimitiveType) setInt(obj, 512)
                }
                fields["height"]?.apply {
                    isAccessible = true
                    if (type == Int::class.javaPrimitiveType) setInt(obj, 512)
                }
            }
        }
        return obj
    }

    private fun applyVoiceNoteOrigin(res: Any) {
        val originField = originFMessageField ?: return
        runCatching {
            if (res is List<*>) {
                for (item in res) {
                    if (item != null && originField.declaringClass.isInstance(item)) {
                        originField.setInt(item, AUDIO_ORIGIN_VOICE_NOTE)
                    }
                }
            } else if (originField.declaringClass.isInstance(res)) {
                originField.setInt(res, AUDIO_ORIGIN_VOICE_NOTE)
            }
        }
    }

    private fun resolveInstanceForClass(targetClass: Class<*>, cached: Any?): Any? {
        if (cached != null && targetClass.isInstance(cached)) return cached

        val actionUser = WppCore.getActionUser()
        if (actionUser != null && targetClass.isInstance(actionUser)) return actionUser

        val convDelegate = WppCore.getConversationDelegate()
        if (convDelegate != null && targetClass.isInstance(convDelegate)) return convDelegate

        // Check fields (depth 1 & depth 2) of live WhatsApp roots so Dagger-injected singletons are always found
        val roots = listOfNotNull(
            actionUser,
            convDelegate,
            WppCore.getCurrentConversation(),
            WppCore.getCurrentActivity(),
            Utils.application
        )
        for (root in roots) {
            findFieldInstance(root, targetClass, maxDepth = 2)?.let { return it }
        }

        return instantiateObjectSmart(targetClass)
    }

    private fun findFieldInstance(holder: Any, targetClass: Class<*>, maxDepth: Int): Any? {
        // Pass 1: direct fields on holder
        var curr: Class<*>? = holder.javaClass
        val nestedCandidates = if (maxDepth > 1) ArrayList<Any>(16) else null
        while (curr != null && curr != Any::class.java) {
            for (f in curr.declaredFields) {
                if (f.type.isPrimitive) continue
                if (targetClass.isAssignableFrom(f.type)) {
                    f.isAccessible = true
                    val v = runCatching { f.get(holder) }.getOrNull()
                    if (v != null) return v
                } else if (nestedCandidates != null && nestedCandidates.size < 48) {
                    val tName = f.type.name
                    if (!f.type.isArray &&
                        !tName.startsWith("java.") &&
                        !tName.startsWith("javax.") &&
                        !tName.startsWith("kotlin.") &&
                        !tName.startsWith("android.") &&
                        !tName.startsWith("androidx.") &&
                        !tName.startsWith("com.google.")
                    ) {
                        f.isAccessible = true
                        val nested = runCatching { f.get(holder) }.getOrNull()
                        if (nested != null && nested !== holder) {
                            nestedCandidates.add(nested)
                        }
                    }
                }
            }
            curr = curr.superclass
        }
        // Pass 2: 2nd-level WhatsApp manager/component holders
        if (nestedCandidates != null) {
            for (nested in nestedCandidates) {
                findFieldInstance(nested, targetClass, maxDepth = 1)?.let { return it }
            }
        }
        return null
    }

    private fun createSafeInterfaceProxy(iface: Class<*>): Any? {
        return runCatching {
            Proxy.newProxyInstance(classLoader, arrayOf(iface)) { proxy, m, _ ->
                when (m.name) {
                    "equals" -> false
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "WaeProxy(${iface.name})"
                    else -> {
                        val rt = m.returnType
                        when {
                            rt == Void.TYPE -> null
                            rt == Boolean::class.javaPrimitiveType || rt == Boolean::class.javaObjectType -> false
                            rt == Int::class.javaPrimitiveType || rt == Int::class.javaObjectType -> 0
                            rt == Long::class.javaPrimitiveType || rt == Long::class.javaObjectType -> 0L
                            rt == String::class.java -> ""
                            List::class.java.isAssignableFrom(rt) -> ArrayList<Any>()
                            Set::class.java.isAssignableFrom(rt) -> HashSet<Any>()
                            Map::class.java.isAssignableFrom(rt) -> HashMap<Any, Any>()
                            else -> ReflectionUtils.getDefaultValue(rt)
                        }
                    }
                }
            }
        }.getOrNull()
    }

    /**
     * Detects small WhatsApp options/flags value classes (such as `X.Buy` in WhatsApp 2.26.47+,
     * which holds `boolean A06`, etc.) while keeping optional entity types (`FMessage`, `Key`, `Jid`,
     * `View`, `Dialog`) nullable so WhatsApp doesn't enter unintended quote/UI branches.
     */
    private fun isOptionsValueStruct(pType: Class<*>): Boolean {
        if (pType.isPrimitive || pType.isInterface || pType.isArray || pType.isEnum) return false
        if (Modifier.isAbstract(pType.modifiers)) return false
        val name = pType.name
        if (name.startsWith("java.") || name.startsWith("javax.") ||
            name.startsWith("android.") || name.startsWith("androidx.") ||
            name.startsWith("kotlin.")
        ) {
            return false
        }
        if (runCatching { FMessageWpp.TYPE.isAssignableFrom(pType) }.getOrDefault(false)) return false
        if (runCatching { FMessageWpp.Key.TYPE.isAssignableFrom(pType) }.getOrDefault(false)) return false
        if (runCatching { FMessageWpp.UserJid.TYPE_JID.isAssignableFrom(pType) }.getOrDefault(false)) return false
        if (android.content.Context::class.java.isAssignableFrom(pType)) return false
        if (android.view.View::class.java.isAssignableFrom(pType)) return false
        if (android.app.Dialog::class.java.isAssignableFrom(pType)) return false

        val instFields = pType.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
        if (instFields.isEmpty() || instFields.size > 24) return false

        val hasBooleanOrIntFlag = instFields.any {
            it.type == Boolean::class.javaPrimitiveType ||
                it.type == Boolean::class.javaObjectType
        }
        if (!hasBooleanOrIntFlag) return false

        val simpleCount = instFields.count { f ->
            val ft = f.type
            ft.isPrimitive ||
                ft.isEnum ||
                Number::class.java.isAssignableFrom(ft) ||
                ft == Boolean::class.javaObjectType ||
                ft == String::class.java ||
                Collection::class.java.isAssignableFrom(ft) ||
                Map::class.java.isAssignableFrom(ft)
        }
        // Pure flag/config holder like X.Buy (majority primitive/value fields and zero SQLite/Context/FMessage fields)
        val hasEntityField = instFields.any { f ->
            val ft = f.type
            runCatching {
                FMessageWpp.TYPE.isAssignableFrom(ft) ||
                    FMessageWpp.Key.TYPE.isAssignableFrom(ft) ||
                    SQLiteDatabase::class.java.isAssignableFrom(ft) ||
                    android.content.Context::class.java.isAssignableFrom(ft)
            }.getOrDefault(false)
        }
        return !hasEntityField && simpleCount * 100 >= instFields.size * 65
    }

    /**
     * Inspects an Android ART / Kotlin `NullPointerException`, identifies the exact null parameter
     * (e.g. `'boolean X.Buy.A06' on a null object reference`) or nested field, populates a safe
     * non-null instance, records the index for future 0ms calls, and signals the caller to retry!
     */
    private fun healNullArgAndRetry(
        npe: NullPointerException,
        paramTypes: Array<Class<*>>,
        callArgs: Array<Any?>,
        createdStructs: MutableList<Any>,
        requiredIndices: MutableSet<Int>
    ): Boolean {
        val msg = npe.message.orEmpty()
        val derefClassName = NPE_CLASS_REGEX.find(msg)?.groupValues?.getOrNull(1)
        val derefClass = derefClassName?.let { cname ->
            runCatching { Class.forName(cname, false, classLoader) }.getOrNull()
        }

        if (derefClassName != null) {
            // 1. Direct parameter match in callArgs
            for (idx in paramTypes.indices) {
                if (callArgs[idx] != null) continue
                val pType = paramTypes[idx]
                val matches = pType.name == derefClassName ||
                    (derefClass != null && (derefClass.isAssignableFrom(pType) || pType.isAssignableFrom(derefClass)))
                if (matches) {
                    val built = buildNonNullFallbackForType(pType, depth = 0) ?: continue
                    callArgs[idx] = built
                    requiredIndices.add(idx)
                    if (!pType.isPrimitive && !pType.name.startsWith("java.")) {
                        createdStructs.add(built)
                    }
                    return true
                }
            }

            // 2. Nested null field inside one of our instantiated struct arguments
            for (holder in ArrayList(createdStructs)) {
                var c: Class<*>? = holder.javaClass
                while (c != null && c != Any::class.java) {
                    for (f in c.declaredFields) {
                        if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                        f.isAccessible = true
                        if (runCatching { f.get(holder) }.getOrNull() != null) continue
                        val ft = f.type
                        val fieldMatches = ft.name == derefClassName ||
                            (derefClass != null && (derefClass.isAssignableFrom(ft) || ft.isAssignableFrom(derefClass)))
                        if (fieldMatches) {
                            val built = buildNonNullFallbackForType(ft, depth = 1) ?: continue
                            runCatching { f.set(holder, built) }
                            if (!ft.name.startsWith("java.")) {
                                createdStructs.add(built)
                            }
                            return true
                        }
                    }
                    c = c.superclass
                }
            }
        }

        // 3. Kotlin Intrinsics.checkNotNullParameter ("Parameter specified as non-null is null: ... parameter <name>")
        if (msg.contains("Parameter specified as non-null is null", ignoreCase = true)) {
            for (idx in paramTypes.indices) {
                if (callArgs[idx] != null) continue
                val pType = paramTypes[idx]
                if (runCatching { FMessageWpp.TYPE.isAssignableFrom(pType) || FMessageWpp.Key.TYPE.isAssignableFrom(pType) }.getOrDefault(false)) {
                    continue
                }
                val built = buildNonNullFallbackForType(pType, depth = 0) ?: continue
                callArgs[idx] = built
                requiredIndices.add(idx)
                if (!pType.isPrimitive && !pType.name.startsWith("java.")) {
                    createdStructs.add(built)
                }
                return true
            }
        }

        return false
    }

    private fun buildNonNullFallbackForType(pType: Class<*>, depth: Int): Any? {
        return when {
            pType == Boolean::class.javaPrimitiveType || pType == Boolean::class.javaObjectType -> false
            pType == Int::class.javaPrimitiveType || pType == Int::class.javaObjectType -> 0
            pType == Long::class.javaPrimitiveType || pType == Long::class.javaObjectType -> 0L
            pType == Float::class.javaPrimitiveType || pType == Float::class.javaObjectType -> 0f
            pType == Double::class.javaPrimitiveType || pType == Double::class.javaObjectType -> 0.0
            pType == Byte::class.javaPrimitiveType || pType == Byte::class.javaObjectType -> 0.toByte()
            pType == Short::class.javaPrimitiveType || pType == Short::class.javaObjectType -> 0.toShort()
            pType == String::class.java || pType == CharSequence::class.java -> ""
            pType.isEnum -> pType.enumConstants?.firstOrNull()
            List::class.java.isAssignableFrom(pType) || Collection::class.java.isAssignableFrom(pType) -> ArrayList<Any>()
            Set::class.java.isAssignableFrom(pType) -> HashSet<Any>()
            Map::class.java.isAssignableFrom(pType) -> HashMap<Any, Any>()
            pType.isArray -> java.lang.reflect.Array.newInstance(pType.componentType!!, 0)
            pType.isInterface -> createSafeInterfaceProxy(pType)
            depth <= 2 -> instantiateObjectSmart(pType, depth + 1)
            else -> null
        }
    }

    private fun instantiateObjectSmart(clazz: Class<*>, depth: Int = 0): Any? {
        if (clazz.isInterface) return createSafeInterfaceProxy(clazz)
        if (clazz.isEnum) return clazz.enumConstants?.firstOrNull()

        // 1. Zero-arg constructor
        runCatching {
            val zeroArg = clazz.declaredConstructors.firstOrNull { it.parameterCount == 0 }
            if (zeroArg != null) {
                zeroArg.isAccessible = true
                return zeroArg.newInstance()
            }
        }

        // 2. Constructors sorted by fewest parameters — try non-null smart defaults first so Kotlin checkNotNullParameter succeeds
        val sortedCtors = clazz.declaredConstructors.sortedBy { it.parameterCount }
        for (ctor in sortedCtors) {
            ctor.isAccessible = true
            val pTypes = ctor.parameterTypes
            runCatching {
                val smartArgs = Array(pTypes.size) { idx ->
                    val pt = pTypes[idx]
                    if (runCatching { FMessageWpp.TYPE.isAssignableFrom(pt) || FMessageWpp.Key.TYPE.isAssignableFrom(pt) }.getOrDefault(false)) {
                        null
                    } else if (depth <= 2) {
                        buildNonNullFallbackForType(pt, depth + 1)
                    } else {
                        ReflectionUtils.getDefaultValue(pt)
                    }
                }
                return ctor.newInstance(*smartArgs)
            }
            runCatching {
                val basicArgs = Array(pTypes.size) { idx ->
                    ReflectionUtils.getDefaultValue(pTypes[idx])
                }
                return ctor.newInstance(*basicArgs)
            }
        }

        // 3. Guaranteed Android ART Unsafe allocation fallback (never fails even if constructors validate arguments)
        return allocateViaUnsafe(clazz)?.also { allocated ->
            // Initialize collection/enum fields so getters don't NPE on uninitialized non-null Kotlin val properties
            runCatching {
                var c: Class<*>? = clazz
                while (c != null && c != Any::class.java) {
                    for (f in c.declaredFields) {
                        if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                        f.isAccessible = true
                        val ft = f.type
                        when {
                            ft.isEnum -> ft.enumConstants?.firstOrNull()?.let { f.set(allocated, it) }
                            List::class.java.isAssignableFrom(ft) -> f.set(allocated, ArrayList<Any>())
                            Set::class.java.isAssignableFrom(ft) -> f.set(allocated, HashSet<Any>())
                            Map::class.java.isAssignableFrom(ft) -> f.set(allocated, HashMap<Any, Any>())
                        }
                    }
                    c = c.superclass
                }
            }
        }
    }

    private fun allocateViaUnsafe(clazz: Class<*>): Any? {
        if (Modifier.isAbstract(clazz.modifiers) || clazz.isInterface) return null
        return runCatching {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val theUnsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafeObj = theUnsafeField.get(null)
            val allocMethod = unsafeClass.getMethod("allocateInstance", Class::class.java)
            allocMethod.invoke(unsafeObj, clazz)
        }.getOrNull()
    }

    private fun queryGlobalMaxMessageId(db: SQLiteDatabase?): Long {
        if (db == null || !db.isOpen) return -1L
        return runCatching {
            db.rawQuery("SELECT COALESCE(MAX(_id), 0) FROM message", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else -1L
            }
        }.getOrDefault(-1L)
    }

    private fun queryMaxMessageId(db: SQLiteDatabase?, chatRowId: Long): Long {
        if (db == null || !db.isOpen || chatRowId <= 0L) return -1L
        return runCatching {
            db.rawQuery(
                "SELECT COALESCE(MAX(_id), 0) FROM message WHERE chat_row_id = ?",
                arrayOf(chatRowId.toString())
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else -1L
            }
        }.getOrDefault(-1L)
    }

    private fun resolveChatRowIdByJid(db: SQLiteDatabase?, rawJid: String): Long {
        if (db == null || !db.isOpen || rawJid.isBlank()) return -1L
        return runCatching {
            db.rawQuery(
                "SELECT c._id FROM chat c JOIN jid j ON j._id = c.jid_row_id WHERE j.raw_string = ? LIMIT 1",
                arrayOf(rawJid)
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else -1L
            }
        }.getOrDefault(-1L)
    }

    private fun resolveChatJid(db: SQLiteDatabase, chatRowId: Long): String? {
        if (chatRowId <= 0L || !db.isOpen) return null
        return runCatching {
            db.rawQuery(
                "SELECT j.raw_string FROM chat c JOIN jid j ON j._id = c.jid_row_id WHERE c._id = ? LIMIT 1",
                arrayOf(chatRowId.toString())
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private fun isAnimatedWebpBytes(webp: ByteArray): Boolean {
        if (webp.size < 24) return false
        val fourCc = String(webp, 12, 4, Charsets.US_ASCII)
        return fourCc == "VP8X" && ((webp[20].toInt() and 0x02) != 0)
    }

    /**
     * Resolves single or multi-item WhatsApp Media Albums strictly targeting ONLY:
     * - Case A: The captioned image/video/GIF/Album itself (`messageType != 0`), including CDN download for incoming media;
     * - Case B: The explicitly marked/quoted image/video/GIF/Album (`!quotedKeyId.isNullOrBlank()`);
     * - Case C: Replying to an audio/voice note with `/figsom` to combine with a photo/video.
     *
     * NEVER falls back to an unquoted earlier video when another video was captioned or marked!
     */
    private fun resolveMediaBatchForCommand(
        db: SQLiteDatabase,
        messageRowId: Long,
        chatRowId: Long,
        messageType: Int,
        wantSound: Boolean
    ): MediaResolutionResult {
        val maxAgeMs = getMaxCaptureAgeMs()
        val nowMs = System.currentTimeMillis()
        var rejectedByAge = false
        var expiredAnchorRowId = -1L

        // 1. Own message media (caption command on an image, video, 1st item of an album, OR FMessageAlbum parent container row)
        val isDirectVisualType = messageType in setOf(1, 3, 13)
        var ownFile: File? = if (isDirectVisualType) queryMediaPathByRowId(db, messageRowId) else null
        if (ownFile == null && isDirectVisualType) {
            for (attempt in 1..55) {
                Thread.sleep(400L)
                ownFile = queryMediaPathByRowId(db, messageRowId)
                if (ownFile != null) break
            }
            if (ownFile == null) {
                // Incoming captioned video/photo from another contact when auto-download hasn't written file_path yet
                ownFile = downloadAndDecryptFromTable(db, "message_media", messageRowId, messageType)
            }
        }

        // 2. Quoted / marked message in message_quoted (retry up to 2.8s because WhatsApp inserts message_quoted right AFTER message)
        var quotedFile: File? = null
        var quotedType = -1
        var quotedKeyId: String? = null
        var quotedOriginalRowId = -1L
        var quotedTimestamp = 0L
        var preExpandedQuotedAlbum: List<AlbumRowMeta> = emptyList()

        val quoteAttempts = when {
            messageType == 0 -> 14
            wantSound -> 2
            else -> 1
        }
        for (qTry in 1..quoteAttempts) {
            val queriedWithType = runCatching {
                db.rawQuery(
                    "SELECT key_id, message_type FROM message_quoted WHERE message_row_id = ? LIMIT 1",
                    arrayOf(messageRowId.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        quotedKeyId = if (cursor.isNull(0)) null else cursor.getString(0)
                        if (!cursor.isNull(1)) quotedType = cursor.getInt(1)
                    }
                }
                true
            }.getOrDefault(false)

            if (!queriedWithType) {
                runCatching {
                    db.rawQuery(
                        "SELECT key_id FROM message_quoted WHERE message_row_id = ? LIMIT 1",
                        arrayOf(messageRowId.toString())
                    ).use { cursor ->
                        if (cursor.moveToFirst() && !cursor.isNull(0)) {
                            quotedKeyId = cursor.getString(0)
                        }
                    }
                }
            }
            if (!quotedKeyId.isNullOrBlank()) break
            if (qTry < quoteAttempts) Thread.sleep(if (messageType == 0) 140L else 100L)
        }

        if (!quotedKeyId.isNullOrBlank()) {
            runCatching {
                db.rawQuery(
                    "SELECT _id, message_type, timestamp FROM message WHERE key_id = ? ORDER BY _id DESC LIMIT 1",
                    arrayOf(quotedKeyId)
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        quotedOriginalRowId = cursor.getLong(0)
                        quotedType = cursor.getInt(1)
                        quotedTimestamp = if (cursor.isNull(2)) 0L else cursor.getLong(2)
                    }
                }
            }

            val isQuotedTooOld = quotedTimestamp > 0L && (nowMs - quotedTimestamp) > maxAgeMs
            if (isQuotedTooOld) {
                rejectedByAge = true
                expiredAnchorRowId = quotedOriginalRowId
            } else {
                // Check official Album expansion FIRST (for 2-item, 3-item, and 4..150-item FMessageAlbum bubbles,
                // where quotedOriginalRowId is an Album container row without its own message_media row!)
                if (messageType == 0 && quotedOriginalRowId > 0L && chatRowId > 0L && quotedType != 2) {
                    preExpandedQuotedAlbum = expandAlbumCluster(
                        db = db,
                        chatRowId = chatRowId,
                        anchorRowId = quotedOriginalRowId,
                        forwardOnly = false,
                        allowChildToExpandParent = false
                    )
                }
                if (preExpandedQuotedAlbum.isEmpty()) {
                    if (quotedOriginalRowId > 0L) {
                        quotedFile = resolveSingleRowMediaFile(db, quotedOriginalRowId, quotedType, allowCdnDownload = false)
                    }
                    if (quotedFile == null) {
                        quotedFile = queryQuotedMediaPathOnDisk(db, messageRowId)
                    }
                    if (quotedFile == null && quotedOriginalRowId > 0L) {
                        quotedFile = downloadAndDecryptFromTable(db, "message_media", quotedOriginalRowId, quotedType)
                    }
                    if (quotedFile == null) {
                        quotedFile = downloadAndDecryptFromTable(db, "message_quoted_media", messageRowId, quotedType)
                    }
                }
            }
        }

        // Case A: The command message ITSELF is a photo/video/GIF/album (`messageType != 0`)
        if (messageType != 0) {
            val separateAudio = if (wantSound && quotedFile != null && isAudioCapable(quotedFile, quotedType)) {
                quotedFile
            } else {
                null
            }

            // Case A1: Caption command was stored directly on an `FMessageAlbum` parent container row (e.g. 2, 3, or 100-item album)
            if (!isDirectVisualType) {
                Thread.sleep(500L)
                var containerChildren = expandAlbumCluster(
                    db = db,
                    chatRowId = chatRowId,
                    anchorRowId = messageRowId,
                    forwardOnly = false,
                    allowChildToExpandParent = true
                )
                if (containerChildren.isNotEmpty()) {
                    var stableTicks = 0
                    var prevCount = containerChildren.size
                    for (poll in 1..24) {
                        if (prevCount >= MAX_ALBUM_ITEMS) break
                        Thread.sleep(450L)
                        val refreshed = expandAlbumCluster(
                            db = db,
                            chatRowId = chatRowId,
                            anchorRowId = messageRowId,
                            forwardOnly = false,
                            allowChildToExpandParent = true
                        )
                        if (refreshed.size > prevCount) {
                            containerChildren = refreshed
                            prevCount = refreshed.size
                            stableTicks = 0
                        } else {
                            stableTicks++
                            if (stableTicks >= 3) break
                        }
                    }
                    val result = ArrayList<ResolvedMediaPair>(containerChildren.size)
                    for (child in containerChildren) {
                        val quickFile = queryMediaPathByRowId(db, child.rowId)
                        if (quickFile != null && isAudioOnly(quickFile, child.messageType)) continue
                        result.add(buildMediaPair(quickFile, child.messageType, separateAudio, child.rowId))
                    }
                    if (result.isNotEmpty()) {
                        return MediaResolutionResult(result, anchorRowId = messageRowId)
                    }
                }
                return MediaResolutionResult(
                    batch = emptyList(),
                    pendingOwnMedia = true,
                    anchorRowId = messageRowId
                )
            }

            // Case A2: Caption command on a direct image/video/GIF (or 1st item of a 2..150-item album)
            if (ownFile != null && !isAudioOnly(ownFile, messageType)) {
                val result = ArrayList<ResolvedMediaPair>()
                result.add(buildMediaPair(ownFile, messageType, separateAudio, messageRowId))

                // Brief yield so WhatsApp finishes inserting uncaptioned sibling rows for 2..150-item outgoing albums
                Thread.sleep(180L)
                var forwardSiblings = expandAlbumCluster(
                    db = db,
                    chatRowId = chatRowId,
                    anchorRowId = messageRowId,
                    forwardOnly = true,
                    allowChildToExpandParent = true
                )
                if (forwardSiblings.size >= 2) {
                    var stableTicks = 0
                    var prevCount = forwardSiblings.size
                    for (poll in 1..24) {
                        if (prevCount >= MAX_ALBUM_ITEMS) break
                        Thread.sleep(450L)
                        val refreshed = expandAlbumCluster(
                            db = db,
                            chatRowId = chatRowId,
                            anchorRowId = messageRowId,
                            forwardOnly = true,
                            allowChildToExpandParent = true
                        )
                        if (refreshed.size > prevCount) {
                            forwardSiblings = refreshed
                            prevCount = refreshed.size
                            stableTicks = 0
                        } else {
                            stableTicks++
                            if (stableTicks >= 3) break
                        }
                    }
                }
                for (sib in forwardSiblings) {
                    if (sib.rowId == messageRowId) continue
                    val quickFile = queryMediaPathByRowId(db, sib.rowId)
                    if (quickFile != null && isAudioOnly(quickFile, sib.messageType)) continue
                    result.add(buildMediaPair(quickFile, sib.messageType, separateAudio, sib.rowId))
                }
                return MediaResolutionResult(result, anchorRowId = messageRowId)
            }
            // IMPORTANT: Never fall back to an earlier video in the chat if the user sent a captioned video that is still transcoding!
            return MediaResolutionResult(
                batch = emptyList(),
                pendingOwnMedia = true,
                anchorRowId = messageRowId
            )
        }

        if (rejectedByAge) {
            return MediaResolutionResult(emptyList(), expiredByAgeLimit = true, anchorRowId = expiredAnchorRowId)
        }

        // Case B & C: User explicitly marked / replied to a message (`!quotedKeyId.isNullOrBlank()`)
        if (!quotedKeyId.isNullOrBlank()) {
            val isQuotedAudio = quotedType == 2 || (quotedFile != null && isAudioOnly(quotedFile, quotedType))

            // Case C: Quoted message is an audio/voice note (never scan unselected earlier chat media!)
            if (isQuotedAudio) {
                return MediaResolutionResult(
                    emptyList(),
                    anchorRowId = quotedOriginalRowId.takeIf { it > 0L } ?: messageRowId
                )
            }

            // Case B: Quoted message is visual media or an Album bubble (2, 3, or 4..150 items)!
            // IMPORTANT: `allowChildToExpandParent = false` ensures that if the user opened an album and marked 1 specific
            // video/photo inside it (or marked 1 standalone video among several sent in chat), ONLY that 1 marked item is used!
            val cluster = if (preExpandedQuotedAlbum.isNotEmpty()) {
                preExpandedQuotedAlbum
            } else if (quotedOriginalRowId > 0L && chatRowId > 0L) {
                expandAlbumCluster(
                    db = db,
                    chatRowId = chatRowId,
                    anchorRowId = quotedOriginalRowId,
                    forwardOnly = false,
                    allowChildToExpandParent = false
                )
            } else {
                emptyList()
            }
            if (cluster.size >= 2 || (cluster.isNotEmpty() && cluster.any { it.rowId != quotedOriginalRowId })) {
                val batch = ArrayList<ResolvedMediaPair>(cluster.size)
                for (item in cluster) {
                    if (item.timestamp > 0L && (nowMs - item.timestamp) > maxAgeMs) continue
                    val quickFile = if (item.rowId == quotedOriginalRowId && quotedFile != null) {
                        quotedFile
                    } else {
                        queryMediaPathByRowId(db, item.rowId)
                    }
                    if (quickFile != null && isAudioOnly(quickFile, item.messageType)) continue
                    // Queue item even if quickFile is null right now so album items resolve/download lazily 1-by-1!
                    batch.add(buildMediaPair(quickFile, item.messageType, null, item.rowId))
                }
                if (batch.isNotEmpty()) {
                    return MediaResolutionResult(batch, anchorRowId = quotedOriginalRowId)
                }
            }

            // Fallback for 2-item / 3-item / N-item `FMessageAlbum` bubbles grouped purely in memory by WhatsApp's UI
            val liveBoundAlbum = resolveLiveBoundAlbumForQuote(quotedKeyId, quotedOriginalRowId)
            if (liveBoundAlbum.size >= 2) {
                val batch = ArrayList<ResolvedMediaPair>(liveBoundAlbum.size)
                for (fm in liveBoundAlbum.take(MAX_ALBUM_ITEMS)) {
                    val ts = fm.timeStamp
                    if (ts > 0L && (nowMs - ts) > maxAgeMs) continue
                    var itemRowId = fm.rowId
                    if (itemRowId <= 0L) {
                        val kid = runCatching { fm.key.messageID }.getOrNull()
                        if (!kid.isNullOrBlank()) {
                            runCatching {
                                db.rawQuery(
                                    "SELECT _id FROM message WHERE key_id = ? ORDER BY _id DESC LIMIT 1",
                                    arrayOf(kid)
                                ).use { c -> if (c.moveToFirst()) itemRowId = c.getLong(0) }
                            }
                        }
                    }
                    val effType = resolveEffectiveMediaType(fm).let { if (it > 0) it else 1 }
                    val quickFile = runCatching { fm.mediaFile }.getOrNull()?.takeIf { it.exists() && it.length() > 0L }
                        ?: (if (itemRowId > 0L) queryMediaPathByRowId(db, itemRowId) else null)
                    if (quickFile != null && isAudioOnly(quickFile, effType)) continue
                    if (quickFile != null || itemRowId > 0L) {
                        batch.add(buildMediaPair(quickFile, effType, null, itemRowId))
                    }
                }
                if (batch.size >= 2) {
                    val anchorId = quotedOriginalRowId.takeIf { it > 0L }
                        ?: batch.first().sourceRowId
                    return MediaResolutionResult(batch, anchorRowId = anchorId)
                }
            }

            if (quotedFile != null) {
                return MediaResolutionResult(
                    listOf(buildMediaPair(quotedFile, quotedType, null, quotedOriginalRowId)),
                    anchorRowId = quotedOriginalRowId
                )
            }
            // Quoted media could not be retrieved — NEVER grab an unrelated earlier video!
            return MediaResolutionResult(
                emptyList(),
                anchorRowId = quotedOriginalRowId.takeIf { it > 0L } ?: messageRowId
            )
        }

        return MediaResolutionResult(emptyList(), anchorRowId = messageRowId)
    }

    /**
     * Resolves 2..150 child `FMessageWpp` items when the user replied directly to a live `ConversationRowAlbum` /
     * `FMessageAlbum` bubble currently bound in `ConversationItemListener.listItems`.
     */
    private fun resolveLiveBoundAlbumForQuote(quotedKeyId: String?, quotedRowId: Long): List<FMessageWpp> {
        if (quotedKeyId.isNullOrBlank() && quotedRowId <= 0L) return emptyList()
        return runCatching {
            val entries = synchronized(ConversationItemListener.listItems) {
                ConversationItemListener.listItems.entries.map { it.key to it.value }
            }
            for ((rowView, bound) in entries) {
                val matchesBoundBubble = (!quotedKeyId.isNullOrBlank() && bound.messageId == quotedKeyId) ||
                    (quotedRowId > 0L && bound.rowId == quotedRowId)
                if (!matchesBoundBubble) continue

                val fromMsg = extractDirectAlbumFMessagesFromInstance(bound.message.getObject())
                if (fromMsg.size >= 2) return@runCatching fromMsg

                val fromView = extractDirectAlbumFMessagesFromInstance(rowView)
                if (fromView.size >= 2) return@runCatching fromView
            }
            emptyList()
        }.getOrDefault(emptyList())
    }

    private fun extractDirectAlbumFMessagesFromInstance(target: Any?): List<FMessageWpp> {
        if (target == null) return emptyList()
        var cls: Class<*>? = target.javaClass
        var depth = 0
        while (cls != null && cls != Any::class.java && cls != View::class.java && cls != ViewGroup::class.java && depth < 8) {
            val pkg = cls.name
            if (pkg.startsWith("android.") || pkg.startsWith("androidx.") || pkg.startsWith("java.")) break

            for (f in cls.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val ft = f.type
                if (!Collection::class.java.isAssignableFrom(ft) && !ft.isArray) continue
                val candidate = runCatching {
                    f.isAccessible = true
                    toValidatedAlbumFMessageList(f.get(target))
                }.getOrDefault(emptyList())
                if (candidate.size >= 2) return candidate
            }

            for (m in cls.declaredMethods) {
                if (Modifier.isStatic(m.modifiers) || m.parameterCount != 0) continue
                val rt = m.returnType
                if (!Collection::class.java.isAssignableFrom(rt) && !rt.isArray) continue
                val candidate = runCatching {
                    m.isAccessible = true
                    toValidatedAlbumFMessageList(m.invoke(target))
                }.getOrDefault(emptyList())
                if (candidate.size >= 2) return candidate
            }

            cls = cls.superclass
            depth++
        }
        return emptyList()
    }

    private fun toValidatedAlbumFMessageList(raw: Any?): List<FMessageWpp> {
        val rawItems: List<*> = when (raw) {
            is Collection<*> -> if (raw.size in 2..160) raw.filterNotNull() else return emptyList()
            is Array<*> -> if (raw.size in 2..160) raw.filterNotNull() else return emptyList()
            else -> return emptyList()
        }
        if (rawItems.size < 2) return emptyList()

        val wrapped: List<FMessageWpp> = when {
            rawItems.all { FMessageWpp.TYPE.isInstance(it) } ->
                rawItems.mapNotNull { runCatching { FMessageWpp(it) }.getOrNull() }
            rawItems.all { FMessageWpp.Key.TYPE.isInstance(it) } ->
                rawItems.mapNotNull { runCatching { FMessageWpp.Key(it).fMessage }.getOrNull() }
            else -> return emptyList()
        }
        if (wrapped.size < 2) return emptyList()

        val firstKey = runCatching { wrapped.first().key }.getOrNull() ?: return emptyList()
        val firstChat = runCatching { firstKey.remoteJid.userRawString }.getOrNull()
        val firstFromMe = firstKey.isFromMe
        val timestamps = ArrayList<Long>(wrapped.size)

        for (fm in wrapped) {
            val k = runCatching { fm.key }.getOrNull() ?: return emptyList()
            if (k.isFromMe != firstFromMe) return emptyList()
            val chat = runCatching { k.remoteJid.userRawString }.getOrNull()
            if (!firstChat.isNullOrBlank() && !chat.isNullOrBlank() && chat != firstChat) return emptyList()
            if (fm.mediaType !in setOf(1, 3, 13) && !fm.isMediaFile) return emptyList()
            val ts = fm.timeStamp
            if (ts > 0L) timestamps.add(ts)
        }
        if (timestamps.size >= 2) {
            timestamps.sort()
            if ((timestamps.last() - timestamps.first()) > 600_000L) return emptyList()
            for (i in 1 until timestamps.size) {
                if ((timestamps[i] - timestamps[i - 1]) > 30_000L) return emptyList()
            }
        }
        return wrapped
    }

    private fun resolveSingleRowMediaFile(
        db: SQLiteDatabase,
        rowId: Long,
        mediaTypeHint: Int,
        allowCdnDownload: Boolean,
        maxPollAttempts: Int = 14
    ): File? {
        var file = queryMediaPathByRowId(db, rowId)
        if (file == null) {
            for (attempt in 1..maxPollAttempts) {
                Thread.sleep(300L)
                file = queryMediaPathByRowId(db, rowId)
                if (file != null) break
            }
        }
        if (file == null && allowCdnDownload) {
            file = downloadAndDecryptFromTable(db, "message_media", rowId, mediaTypeHint)
        }
        return file
    }

    /**
     * Strictly resolves ONLY genuine WhatsApp 4+ Media Albums (up to 150 items) — NEVER grouping separate photos/videos sent in chat!
     *
     * Uses WhatsApp's own official SQLite album links:
     * 1. `message_association` (`parent_message_row_id` <-> `associated_message_row_id`, including Item #1 stored as `parent_message_row_id`!).
     * 2. `message.message_group_id > 0` (when WhatsApp links 4+ items via a shared non-zero group ID).
     * 3. Non-visual `FMessageAlbum` container row (`message_type` e.g. 73/83/101, not 0/1/2/3/13/20), or
     *    `forwardOnly` outgoing 4+ gallery batch sent together (`>= 4` items).
     */
    private fun expandAlbumCluster(
        db: SQLiteDatabase,
        chatRowId: Long,
        anchorRowId: Long,
        forwardOnly: Boolean,
        allowChildToExpandParent: Boolean = false
    ): List<AlbumRowMeta> {
        if (!db.isOpen || chatRowId <= 0L || anchorRowId <= 0L) return emptyList()

        // 1. Official WhatsApp `message_association` table
        val (associatedRows, isChildOfParentAlbum) = queryAssociatedAlbumRows(
            db = db,
            anchorRowId = anchorRowId,
            forwardOnly = forwardOnly,
            allowChildToExpandParent = allowChildToExpandParent
        )
        if (associatedRows.isNotEmpty()) {
            return associatedRows.take(MAX_ALBUM_ITEMS)
        }
        // If user explicitly marked 1 specific child item inside an opened album (`!allowChildToExpandParent`), stop here!
        if (isChildOfParentAlbum && !allowChildToExpandParent) {
            return emptyList()
        }

        // 2. Official WhatsApp `message_group_id > 0` column on `message` table (supports 2, 3, and 4..150-item Albums)
        val groupedRows = queryMessageGroupAlbumRows(db, chatRowId, anchorRowId, forwardOnly)
        if (groupedRows.size >= 2) {
            return groupedRows.take(MAX_ALBUM_ITEMS)
        }

        // 3. Parent Album container row (`message_type` not in 0/1/2/3/13/20, e.g. 73/83 "2 fotos", "3 fotos", "100 mídias")
        //    OR outgoing captioned 2+ gallery batch (`forwardOnly == true`)
        // Fast-path: when `!forwardOnly`, regular visual/text messages never expand via window scan — skip the 700-row query!
        if (!forwardOnly) {
            val anchorType = runCatching {
                db.rawQuery(
                    "SELECT message_type FROM message WHERE _id = ? LIMIT 1",
                    arrayOf(anchorRowId.toString())
                ).use { c -> if (c.moveToFirst()) c.getInt(0) else -1 }
            }.getOrDefault(-1)
            if (anchorType in setOf(0, 1, 2, 3, 9, 13, 20, 82)) return emptyList()
        }

        val minId = if (forwardOnly) anchorRowId else (anchorRowId - 350L).coerceAtLeast(1L)
        val maxId = anchorRowId + 350L
        val rows = queryAlbumWindowRows(db, chatRowId, minId, maxId)
        val anchorIdx = rows.indexOfFirst { it.rowId == anchorRowId }
        if (anchorIdx < 0) return emptyList()
        val anchor = rows[anchorIdx]

        if (anchor.messageType !in setOf(1, 3, 13)) {
            if (anchor.messageType in setOf(0, 2, 9, 20, 82)) return emptyList()
            val gathered = ArrayList<AlbumRowMeta>()
            if (!forwardOnly) {
                var backIdx = anchorIdx - 1
                var prevTs = anchor.timestamp
                while (backIdx >= 0 && gathered.size < MAX_ALBUM_ITEMS) {
                    val r = rows[backIdx]
                    if (r.fromMe != anchor.fromMe || abs(r.timestamp - prevTs) > 6_000L) break
                    if (r.messageType in setOf(1, 3, 13)) {
                        gathered.add(0, r)
                        prevTs = r.timestamp
                    } else if (gathered.isNotEmpty()) {
                        break
                    }
                    backIdx--
                }
            }
            var fwdIdx = anchorIdx + 1
            var prevFwdTs = anchor.timestamp
            while (fwdIdx < rows.size && gathered.size < MAX_ALBUM_ITEMS) {
                val r = rows[fwdIdx]
                if (r.fromMe != anchor.fromMe || abs(r.timestamp - prevFwdTs) > 6_000L) break
                if (r.messageType in setOf(1, 3, 13)) {
                    gathered.add(r)
                    prevFwdTs = r.timestamp
                } else if (gathered.isNotEmpty()) {
                    break
                }
                fwdIdx++
            }
            return if (gathered.size >= 2) gathered else emptyList()
        }

        // For regular visual messages (`message_type in 1, 3, 13`), ONLY expand when sending an outgoing
        // captioned 2+ gallery album (`forwardOnly == true`)!
        // NEVER scan neighbors for already-sent standalone messages in chat (prevents grabbing unselected videos/images!).
        if (!forwardOnly) {
            return emptyList()
        }

        var endIdx = anchorIdx
        while (endIdx + 1 < rows.size && (endIdx - anchorIdx + 1) < MAX_ALBUM_ITEMS) {
            val curr = rows[endIdx]
            val next = rows[endIdx + 1]
            if (next.messageType !in setOf(1, 3, 13)) break
            if (next.fromMe != anchor.fromMe) break
            if (next.text.isNotBlank()) break
            if (next.rowId - curr.rowId > 5L) break
            if (abs(next.timestamp - curr.timestamp) > 5_000L) break
            endIdx++
        }

        val batch = rows.subList(anchorIdx, endIdx + 1).filter { it.messageType in setOf(1, 3, 13) }
        return if (batch.size >= 2) batch else emptyList()
    }

    private fun queryAssociatedAlbumRows(
        db: SQLiteDatabase,
        anchorRowId: Long,
        forwardOnly: Boolean,
        allowChildToExpandParent: Boolean
    ): Pair<List<AlbumRowMeta>, Boolean> {
        if (!db.isOpen || anchorRowId <= 0L) return Pair(emptyList(), false)
        return runCatching<Pair<List<AlbumRowMeta>, Boolean>> {
            val childIds = LinkedHashSet<Long>()
            var isChildOfAlbum = false

            // Case 1: anchorRowId IS `parent_message_row_id` in `message_association`.
            // CRITICAL: In WhatsApp's `message_association` schema, Item #1 of the album IS `parent_message_row_id` itself
            // (or `parent_message_row_id` is an FMessageAlbum container row) while `associated_message_row_id` stores child items!
            val directAssociated = ArrayList<Long>()
            db.rawQuery(
                "SELECT associated_message_row_id FROM message_association WHERE parent_message_row_id = ? ORDER BY associated_message_row_id ASC",
                arrayOf(anchorRowId.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    directAssociated.add(c.getLong(0))
                }
            }
            if (directAssociated.isNotEmpty()) {
                childIds.add(anchorRowId)
                childIds.addAll(directAssociated)
            }

            // Case 2: anchorRowId is one of the child media rows (`associated_message_row_id`) inside an album
            if (childIds.isEmpty()) {
                var parentId = -1L
                db.rawQuery(
                    "SELECT parent_message_row_id FROM message_association WHERE associated_message_row_id = ? LIMIT 1",
                    arrayOf(anchorRowId.toString())
                ).use { c ->
                    if (c.moveToFirst()) parentId = c.getLong(0)
                }
                if (parentId > 0L) {
                    val siblingIds = LinkedHashSet<Long>()
                    siblingIds.add(parentId)
                    db.rawQuery(
                        "SELECT associated_message_row_id FROM message_association WHERE parent_message_row_id = ? ORDER BY associated_message_row_id ASC",
                        arrayOf(parentId.toString())
                    ).use { c ->
                        while (c.moveToNext()) {
                            siblingIds.add(c.getLong(0))
                        }
                    }
                    if (siblingIds.size >= 2) {
                        isChildOfAlbum = true
                        if (allowChildToExpandParent || forwardOnly) {
                            childIds.addAll(siblingIds)
                        }
                    }
                }
            }

            if (childIds.size < 2) return@runCatching Pair(emptyList<AlbumRowMeta>(), isChildOfAlbum)

            val idListSql = childIds.joinToString(",")
            val out = ArrayList<AlbumRowMeta>(childIds.size)
            db.rawQuery(
                "SELECT _id, message_type, from_me, timestamp, text_data FROM message " +
                    "WHERE _id IN ($idListSql) AND message_type IN (1, 3, 13) ORDER BY _id ASC",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        AlbumRowMeta(
                            rowId = c.getLong(0),
                            messageType = c.getInt(1),
                            fromMe = c.getInt(2),
                            timestamp = c.getLong(3),
                            senderJidRowId = -1L,
                            text = if (c.isNull(4)) "" else c.getString(4).orEmpty().trim()
                        )
                    )
                }
            }
            val resultList: List<AlbumRowMeta> = if (out.size >= 2) out else emptyList()
            Pair(resultList, isChildOfAlbum)
        }.getOrDefault(Pair(emptyList(), false))
    }

    private fun queryMessageGroupAlbumRows(
        db: SQLiteDatabase,
        chatRowId: Long,
        anchorRowId: Long,
        forwardOnly: Boolean
    ): List<AlbumRowMeta> {
        if (!db.isOpen || chatRowId <= 0L || anchorRowId <= 0L) return emptyList()
        return runCatching<List<AlbumRowMeta>> {
            var groupId = 0L
            db.rawQuery(
                "SELECT COALESCE(message_group_id, 0) FROM message WHERE _id = ? AND chat_row_id = ? LIMIT 1",
                arrayOf(anchorRowId.toString(), chatRowId.toString())
            ).use { c ->
                if (c.moveToFirst()) groupId = c.getLong(0)
            }
            if (groupId <= 0L) return@runCatching emptyList<AlbumRowMeta>()

            val out = ArrayList<AlbumRowMeta>(16)
            val sql = if (forwardOnly) {
                "SELECT _id, message_type, from_me, timestamp, text_data FROM message " +
                    "WHERE chat_row_id = ? AND message_group_id = ? AND _id >= ? AND message_type IN (1, 3, 13) ORDER BY _id ASC"
            } else {
                "SELECT _id, message_type, from_me, timestamp, text_data FROM message " +
                    "WHERE chat_row_id = ? AND message_group_id = ? AND message_type IN (1, 3, 13) ORDER BY _id ASC"
            }
            val args = if (forwardOnly) {
                arrayOf(chatRowId.toString(), groupId.toString(), anchorRowId.toString())
            } else {
                arrayOf(chatRowId.toString(), groupId.toString())
            }
            db.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        AlbumRowMeta(
                            rowId = c.getLong(0),
                            messageType = c.getInt(1),
                            fromMe = c.getInt(2),
                            timestamp = c.getLong(3),
                            senderJidRowId = -1L,
                            text = if (c.isNull(4)) "" else c.getString(4).orEmpty().trim()
                        )
                    )
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun queryAlbumWindowRows(
        db: SQLiteDatabase,
        chatRowId: Long,
        minId: Long,
        maxId: Long
    ): List<AlbumRowMeta> {
        val out = ArrayList<AlbumRowMeta>(24)
        val args = arrayOf(chatRowId.toString(), minId.toString(), maxId.toString())
        val queriedWithSender = runCatching {
            db.rawQuery(
                "SELECT _id, message_type, from_me, timestamp, COALESCE(sender_jid_row_id, -1), text_data " +
                    "FROM message WHERE chat_row_id = ? AND _id BETWEEN ? AND ? ORDER BY _id ASC",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        AlbumRowMeta(
                            rowId = c.getLong(0),
                            messageType = c.getInt(1),
                            fromMe = c.getInt(2),
                            timestamp = c.getLong(3),
                            senderJidRowId = c.getLong(4),
                            text = if (c.isNull(5)) "" else c.getString(5).orEmpty().trim()
                        )
                    )
                }
            }
            true
        }.getOrDefault(false)

        if (!queriedWithSender) {
            out.clear()
            runCatching {
                db.rawQuery(
                    "SELECT _id, message_type, from_me, timestamp, text_data " +
                        "FROM message WHERE chat_row_id = ? AND _id BETWEEN ? AND ? ORDER BY _id ASC",
                    args
                ).use { c ->
                    while (c.moveToNext()) {
                        out.add(
                            AlbumRowMeta(
                                rowId = c.getLong(0),
                                messageType = c.getInt(1),
                                fromMe = c.getInt(2),
                                timestamp = c.getLong(3),
                                senderJidRowId = -1L,
                                text = if (c.isNull(4)) "" else c.getString(4).orEmpty().trim()
                            )
                        )
                    }
                }
            }
        }
        return out
    }

    private fun buildMediaPair(
        visualFile: File?,
        visualType: Int,
        separateAudioFile: File?,
        sourceRowId: Long = -1L
    ): ResolvedMediaPair {
        val isGif = visualType == 13 ||
            visualFile?.extension?.equals("gif", ignoreCase = true) == true ||
            visualFile?.parentFile?.name?.contains("Gif", ignoreCase = true) == true
        val isVideo = (visualFile != null && isVideoFile(visualFile)) || visualType == 3 || isGif
        return ResolvedMediaPair(
            visualFile = visualFile,
            visualType = visualType,
            isGif = isGif,
            isVideo = isVideo,
            separateAudioFile = separateAudioFile,
            sourceRowId = sourceRowId
        )
    }

    private fun isAudioOnly(file: File, messageType: Int): Boolean {
        if (messageType == 2) return true
        val ext = file.extension.lowercase(Locale.ROOT)
        return ext in setOf("opus", "ogg", "mp3", "m4a", "aac", "wav")
    }

    private fun isAudioCapable(file: File, messageType: Int): Boolean {
        return isAudioOnly(file, messageType) || isVideoFile(file) || messageType == 3
    }

    private fun queryMediaPathByRowId(db: SQLiteDatabase, rowId: Long): File? {
        if (!db.isOpen) return null
        val relPath = runCatching {
            db.rawQuery(
                "SELECT file_path FROM message_media WHERE message_row_id = ? LIMIT 1",
                arrayOf(rowId.toString())
            ).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }

        if (relPath != null) {
            resolveMediaPathOnDisk(relPath)?.let { return it }
        }

        // Deduplicated file_hash lookup: if this row's file_path is null/moved, check other message_media rows with identical file_hash
        return runCatching {
            db.rawQuery(
                "SELECT mm2.file_path FROM message_media mm1 " +
                    "JOIN message_media mm2 ON mm1.file_hash = mm2.file_hash " +
                    "WHERE mm1.message_row_id = ? AND mm1.file_hash IS NOT NULL AND mm2.file_path IS NOT NULL LIMIT 6",
                arrayOf(rowId.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val altPath = cursor.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                    resolveMediaPathOnDisk(altPath)?.let { return@use it }
                }
                null
            }
        }.getOrNull()
    }

    private fun queryQuotedMediaPathOnDisk(db: SQLiteDatabase, replyRowId: Long): File? {
        if (!db.isOpen) return null
        val relPath = runCatching {
            db.rawQuery(
                "SELECT file_path FROM message_quoted_media WHERE message_row_id = ? LIMIT 1",
                arrayOf(replyRowId.toString())
            ).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return resolveMediaPathOnDisk(relPath)
    }

    /**
     * Downloads and decrypts undownloaded/quoted media directly from WhatsApp's CDN (`mmg.whatsapp.net`)
     * using dynamic `PRAGMA table_info` inspection on `message_media` or `message_quoted_media`
     * so schema differences across WhatsApp 2.26.40..2.26.48 never throw SQLiteException.
     */
    private fun downloadAndDecryptFromTable(
        db: SQLiteDatabase,
        tableName: String,
        rowId: Long,
        mediaTypeHint: Int
    ): File? {
        if (!db.isOpen || rowId <= 0L) return null
        return runCatching {
            val cols = HashSet<String>()
            db.rawQuery("PRAGMA table_info($tableName)", null).use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext() && nameIdx >= 0) {
                    c.getString(nameIdx)?.let(cols::add)
                }
            }
            if ("media_key" !in cols) return@runCatching null

            val urlCol = when {
                "message_url" in cols -> "message_url"
                "url" in cols -> "url"
                else -> "NULL"
            }
            val pathCol = if ("direct_path" in cols) "direct_path" else "NULL"
            val mimeCol = when {
                "mime_type" in cols -> "mime_type"
                "mimetype" in cols -> "mimetype"
                else -> "NULL"
            }

            var url: String? = null
            var directPath: String? = null
            var mediaKey: ByteArray? = null
            var mimeType: String? = null

            db.rawQuery(
                "SELECT $urlCol, $pathCol, media_key, $mimeCol FROM $tableName WHERE message_row_id = ? LIMIT 1",
                arrayOf(rowId.toString())
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@runCatching null
                url = if (cursor.isNull(0)) null else cursor.getString(0)
                directPath = if (cursor.isNull(1)) null else cursor.getString(1)
                mediaKey = if (cursor.isNull(2)) null else cursor.getBlob(2)
                mimeType = if (cursor.isNull(3)) null else cursor.getString(3)
            }

            val keyBytes = mediaKey?.takeIf { it.size == 32 } ?: return@runCatching null
            val finalUrl = when {
                !directPath.isNullOrBlank() -> "https://mmg.whatsapp.net$directPath"
                !url.isNullOrBlank() && url!!.startsWith("https://") -> url!!
                else -> return@runCatching null
            }

            val mime = mimeType.orEmpty().lowercase(Locale.ROOT)
            val hkdfInfo = when {
                mediaTypeHint == 2 || mime.startsWith("audio") -> "WhatsApp Audio Keys"
                mediaTypeHint == 3 || mediaTypeHint == 13 || mime.startsWith("video") || mime.contains("gif") -> "WhatsApp Video Keys"
                mediaTypeHint == 9 -> "WhatsApp Document Keys"
                else -> "WhatsApp Image Keys"
            }
            val ext = when {
                mime.contains("gif") || mediaTypeHint == 13 -> "gif"
                mime.startsWith("video") || mediaTypeHint == 3 -> "mp4"
                mime.contains("opus") || mime.contains("ogg") || mediaTypeHint == 2 -> "opus"
                mime.contains("mpeg") || mime.contains("mp3") -> "mp3"
                mime.contains("webp") -> "webp"
                else -> "jpg"
            }

            StickerBotConsole.emitFromXposed(Utils.application, "Baixando e descriptografando mídia do servidor do WhatsApp...")
            val outDir = File(Utils.application.cacheDir, "sticker_bot").apply { mkdirs() }
            val tsNow = System.currentTimeMillis()
            // Clean up any stale temporary download/sticker files older than 10 minutes
            runCatching {
                outDir.listFiles()?.forEach { f ->
                    if ((f.name.startsWith("hist_") || f.name.startsWith("enc_") || f.name.startsWith("sticker_")) &&
                        tsNow - f.lastModified() > 600_000L
                    ) {
                        f.delete()
                    }
                }
            }

            val tempEncFile = File(outDir, "enc_${rowId}_$tsNow.bin")
            val outFile = File(outDir, "hist_${rowId}_$tsNow.$ext")
            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .build()

                val downloadedOk = client.newCall(Request.Builder().url(finalUrl).build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val bodyStream = resp.body.byteStream()
                    FileOutputStream(tempEncFile).use { fos ->
                        val ioBuf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val r = bodyStream.read(ioBuf)
                            if (r < 0) break
                            total += r
                            if (total > MAX_INPUT_FILE_BYTES + 16_384L) return@use false
                            fos.write(ioBuf, 0, r)
                        }
                        total > 26L
                    }
                }
                if (!downloadedOk || !tempEncFile.exists()) {
                    outFile.delete()
                    return@runCatching null
                }

                // Exclude trailing 10-byte WhatsApp HMAC-SHA256 MAC and stream AES-CBC decryption with 16 KB buffer
                // (~32 KB Java heap instead of 128 MB ByteArray allocations inside com.whatsapp!)
                val cipherPayloadBytes = tempEncFile.length() - 10L
                if (cipherPayloadBytes <= 16L || (cipherPayloadBytes % 16L) != 0L) {
                    outFile.delete()
                    return@runCatching null
                }

                val derived = HKDF.createFor(3).deriveSecrets(
                    keyBytes,
                    hkdfInfo.toByteArray(Charsets.UTF_8),
                    112
                )
                val iv = derived.copyOfRange(0, 16)
                val cipherKey = derived.copyOfRange(16, 48)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(cipherKey, "AES"), IvParameterSpec(iv))

                FileInputStream(tempEncFile).use { fis ->
                    FileOutputStream(outFile).use { fos ->
                        val inBuf = ByteArray(16 * 1024)
                        var remaining = cipherPayloadBytes
                        while (remaining > 0L) {
                            val want = minOf(inBuf.size.toLong(), remaining).toInt()
                            val n = fis.read(inBuf, 0, want)
                            if (n <= 0) break
                            remaining -= n
                            val decChunk = cipher.update(inBuf, 0, n)
                            if (decChunk != null && decChunk.isNotEmpty()) {
                                fos.write(decChunk)
                            }
                        }
                        if (remaining != 0L) {
                            throw IllegalStateException("Truncated encrypted media stream")
                        }
                        val tail = cipher.doFinal()
                        if (tail != null && tail.isNotEmpty()) {
                            fos.write(tail)
                        }
                    }
                }
                outFile.takeIf { it.exists() && it.length() > 0L }
            } catch (e: Throwable) {
                outFile.delete()
                null
            } finally {
                tempEncFile.delete()
            }
        }.getOrNull()
    }

    private fun resolveMediaPathOnDisk(relPath: String): File? {
        val app = Utils.application
        val extStorage = Environment.getExternalStorageDirectory()
        val pkg = app.packageName
        val appLabel = runCatching {
            app.packageManager.getApplicationLabel(app.applicationInfo).toString()
        }.getOrDefault("WhatsApp")

        val candidates = ArrayList<File>(16).apply {
            add(File(relPath))
            add(File(WppCore.getRootWhatsAppDir(), relPath))
            add(File(extStorage, "Android/media/$pkg/$appLabel/$relPath"))
            add(File(extStorage, "Android/media/$pkg/WhatsApp/$relPath"))
            add(File(extStorage, "Android/media/$pkg/WhatsApp Business/$relPath"))
            add(File(extStorage, "$appLabel/$relPath"))
            add(File(extStorage, "WhatsApp/$relPath"))
            add(File(extStorage, relPath))
            add(File(Utils.getAccountDataDir(), relPath))

            // Also check Sent / Private subfolders by bare filename if moved
            val fileName = File(relPath).name
            if (fileName.isNotBlank()) {
                val mediaRoot = File(extStorage, "Android/media/$pkg/$appLabel/Media")
                for (folder in arrayOf("WhatsApp Video", "WhatsApp Images", "WhatsApp Animated Gifs", "WhatsApp Audio")) {
                    add(File(mediaRoot, "$folder/$fileName"))
                    add(File(mediaRoot, "$folder/Sent/$fileName"))
                    add(File(mediaRoot, "$folder/Private/$fileName"))
                }
            }
        }
        return candidates.firstOrNull { it.exists() && it.isFile && it.length() > 0L }
    }

    /**
     * Parses commands strictly prefixed with `/` (as requested by the user):
     * 1) `/fig` — Image, Video, or GIF sticker (without audio)
     * 2) `/figsom` — Sticker with Audio 🔊
     * 3) `/limites` — Shows video, image, and audio limits
     */
    private fun parseCommand(text: String): BotCmd? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("/")) return null
        val firstToken = trimmed.split(Regex("\\s+"), limit = 2).firstOrNull()
            ?.removePrefix("/")
            ?.let(::normalizeToken)
            ?: return null
        return when (firstToken) {
            "fig", "s", "figurinha", "sticker" -> BotCmd.STICKER
            "figsom", "ss", "som", "fs", "figaudio" -> BotCmd.SOUND_STICKER
            "limites", "limite", "ajuda", "menu", "comandos" -> BotCmd.LIMITS
            else -> null
        }
    }

    /**
     * Parses kuebot-style options after `/fig` or `/figsom`:
     * - Mode: `cortar` (default), `inteiro`/`ajustar`, `esticar`, `redondo`
     * - Time range: `3-8` (from 3s to 8s), `1:05-1:10`, or `5s` (first 5 seconds)
     * - `/figsom` flags: `parada` (still frame from video with up to 10s sound), `longo` (up to 10s anim / 20s still)
     * - Caption color: `branco`, `preto`, `vermelho`, `azul`, `verde`, `amarelo`, `rosa`, `roxo`, `laranja`, `ciano`, `dourado`
     * - Remaining words become the meme caption at the bottom of the sticker.
     */
    private fun parseStickerOptions(
        rawText: String,
        isSoundCmd: Boolean,
        isVideo: Boolean
    ): WebpStickerEncoder.StickerOptions {
        val tokens = rawText.trim().split(Regex("\\s+")).drop(1).filter { it.isNotEmpty() }
        var fitMode: WebpStickerEncoder.FitMode? = null
        var startMs: Long? = null
        var durationMs: Long? = null
        var stillFromVideo = false
        var longSound = false
        var separateAudio = false
        var compactMode = false
        var captionColor: Int? = null

        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            val norm = normalizeToken(tok)
            val dotTok = tok.replace(',', '.')
            val rangeMatch = TIME_RANGE_REGEX.matchEntire(dotTok)
            val durMatch = DURATION_REGEX.matchEntire(dotTok)

            if (fitMode == null && MODE_ALIASES.containsKey(norm)) {
                fitMode = MODE_ALIASES[norm]
            } else if (captionColor == null && CAPTION_COLORS.containsKey(norm)) {
                captionColor = CAPTION_COLORS[norm]
            } else if (norm in COMPACT_FLAGS && !compactMode) {
                compactMode = true
            } else if (isSoundCmd && norm in STILL_FLAGS && !stillFromVideo) {
                stillFromVideo = true
            } else if (norm in LONG_FLAGS && !longSound) {
                longSound = true
            } else if (isSoundCmd && norm in SEPARATE_FLAGS && !separateAudio) {
                separateAudio = true
            } else if (rangeMatch != null && startMs == null) {
                val aSec = parseTimeSeconds(rangeMatch.groupValues[1])
                val bSec = parseTimeSeconds(rangeMatch.groupValues[2])
                if (bSec <= aSec) break
                startMs = (aSec * 1000.0).toLong()
                durationMs = ((bSec - aSec) * 1000.0).toLong()
            } else if (durMatch != null && durationMs == null) {
                val dSec = durMatch.groupValues[1].toDoubleOrNull() ?: break
                if (dSec <= 0.0) break
                durationMs = (dSec * 1000.0).toLong()
            } else {
                break
            }
            i++
        }

        val caption = tokens.subList(i, tokens.size).joinToString(" ")
        val defaultDur = when {
            isSoundCmd -> WebpStickerEncoder.DEFAULT_SOUND_ANIM_DURATION_MS // 60s full clip by default!
            longSound -> WebpStickerEncoder.MAX_ANIM_DURATION_MS // /fig longo -> up to 60s
            else -> WebpStickerEncoder.DEFAULT_ANIM_DURATION_MS // /fig default -> 10s
        }
        val maxDur = WebpStickerEncoder.MAX_ANIM_DURATION_MS // 60_000L (60s)

        return WebpStickerEncoder.StickerOptions(
            fitMode = fitMode ?: WebpStickerEncoder.FitMode.CROP,
            startMs = (startMs ?: 0L).coerceAtLeast(0L),
            durationMs = minOf(durationMs ?: defaultDur, maxDur),
            keepDuration = isSoundCmd,
            stillFromVideo = stillFromVideo,
            longSound = longSound,
            separateAudio = separateAudio,
            caption = caption,
            captionColor = captionColor ?: Color.WHITE,
            highQuality = !compactMode
        )
    }

    private fun parseTimeSeconds(raw: String): Double {
        val clean = raw.removeSuffix("s").removeSuffix("S")
        return if (clean.contains(':')) {
            val parts = clean.split(':')
            val m = parts.getOrNull(0)?.toDoubleOrNull() ?: 0.0
            val s = parts.getOrNull(1)?.toDoubleOrNull() ?: 0.0
            m * 60.0 + s
        } else {
            clean.toDoubleOrNull() ?: 0.0
        }
    }

    private fun normalizeToken(input: String): String {
        val nfd = Normalizer.normalize(input.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return nfd.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace("-", "")
            .replace("_", "")
    }

    private fun isVideoFile(file: File): Boolean {
        val ext = file.extension.lowercase(Locale.ROOT)
        return ext in setOf("mp4", "mkv", "webm", "3gp", "mov", "gif")
    }

    override fun getPluginName(): String = "Sticker Bot"

    companion object {
        const val PREF_BOT_ENABLED = "sticker_bot_enabled"
        const val PREF_SOUND_ENGINE_ENABLED = "sticker_bot_sound_engine_enabled"
        const val PREF_BOT_SELF_ONLY = "sticker_bot_self_only"
        const val PREF_BOT_ALLOW_PRIVATE = "sticker_bot_allow_private"
        const val PREF_BOT_ALLOW_GROUPS = "sticker_bot_allow_groups"
        const val PREF_BOT_CONTEXT_SHORTCUT = "sticker_bot_context_shortcut"
        const val PREF_BOT_MAX_AGE_MINUTES = "sticker_bot_max_age_minutes"
        const val PREF_BOT_PACK = "sticker_bot_pack"
        const val PREF_BOT_AUTHOR = "sticker_bot_author"

        const val ACTION_STUDIO_SEND_STICKER = "com.wmods.wppenhacer.BOT_STUDIO_SEND"
        const val EXTRA_WEBP_PATH = "webp_path"
        const val EXTRA_OPUS_PATH = "opus_path"
        const val EXTRA_TARGET_PHONE = "target_phone"

        private const val MEDIA_TYPE_AUDIO = 2
        private const val MEDIA_TYPE_STICKER = 20
        private const val AUDIO_ORIGIN_VOICE_NOTE = 1
        private const val MAX_INPUT_FILE_BYTES = 64L * 1024L * 1024L
        private const val MAX_ALBUM_ITEMS = 150

        private val TIME_RANGE_REGEX =
            Regex("^(\\d+(?::\\d{1,2})?(?:\\.\\d+)?)s?-(\\d+(?::\\d{1,2})?(?:\\.\\d+)?)s?$", RegexOption.IGNORE_CASE)
        private val DURATION_REGEX =
            Regex("^(\\d+(?:\\.\\d+)?)s$", RegexOption.IGNORE_CASE)
        private val NPE_CLASS_REGEX =
            Regex("'[^']*?\\s+([A-Za-z0-9_.\$]+)\\.[A-Za-z0-9_\$<>]+(?:\\([^)]*\\))?'\\s+on a null object reference")

        private val MODE_ALIASES = mapOf(
            "cortar" to WebpStickerEncoder.FitMode.CROP,
            "cortado" to WebpStickerEncoder.FitMode.CROP,
            "quadrado" to WebpStickerEncoder.FitMode.CROP,
            "crop" to WebpStickerEncoder.FitMode.CROP,
            "inteiro" to WebpStickerEncoder.FitMode.CONTAIN,
            "inteira" to WebpStickerEncoder.FitMode.CONTAIN,
            "ajustar" to WebpStickerEncoder.FitMode.CONTAIN,
            "original" to WebpStickerEncoder.FitMode.CONTAIN,
            "bordas" to WebpStickerEncoder.FitMode.CONTAIN,
            "esticar" to WebpStickerEncoder.FitMode.STRETCH,
            "esticado" to WebpStickerEncoder.FitMode.STRETCH,
            "esticada" to WebpStickerEncoder.FitMode.STRETCH,
            "redondo" to WebpStickerEncoder.FitMode.CIRCLE,
            "redonda" to WebpStickerEncoder.FitMode.CIRCLE,
            "circulo" to WebpStickerEncoder.FitMode.CIRCLE,
            "bola" to WebpStickerEncoder.FitMode.CIRCLE
        )

        private val STILL_FLAGS = setOf("parada", "parado", "estatica")
        private val LONG_FLAGS = setOf("longo", "longa", "estendido", "estendida")
        private val SEPARATE_FLAGS = setOf("separado", "separados", "voz")
        private val COMPACT_FLAGS = setOf("500kb", "compacto", "compacta", "leve")

        private val CAPTION_COLORS = mapOf(
            "branco" to Color.parseColor("#FFFFFF"),
            "preto" to Color.parseColor("#111111"),
            "vermelho" to Color.parseColor("#FF2D2D"),
            "azul" to Color.parseColor("#2D8CFF"),
            "verde" to Color.parseColor("#2EE66B"),
            "amarelo" to Color.parseColor("#FFE11A"),
            "rosa" to Color.parseColor("#FF5EC4"),
            "roxo" to Color.parseColor("#9B5CFF"),
            "laranja" to Color.parseColor("#FF8C1A"),
            "ciano" to Color.parseColor("#1AE5FF"),
            "dourado" to Color.parseColor("#FFC83D")
        )

        private val LIMITS_MESSAGE = """
            🤖 *WA-NI-ULTRA — Comandos e Limites HD*
            
            🖼️ */fig* ou */s* — Figurinha de Foto, Vídeo sem som, GIF ou Álbum
            • Envie na legenda ou respondendo (marcando) a mídia/álbum.
            • Modos opcionais: _cortar_ (padrão 512×512), _inteiro_ (sem cortar), _esticar_, _redondo_
            • Trecho opcional: _/s 2-15_ (do 2s ao 15s), _/fig 25s_ ou _/fig longo_ (até 60s)
            • Legenda opcional: _/s redondo amarelo bom dia_
            
            🔊 */figsom* ou */ss* — Exclusivo para Vídeos com Som (Qualidade Ultra 1 MB · até 60s)
            • Envie ou responda (marque) um *vídeo com áudio* ou *álbum de vídeos* usando */figsom* ou */ss*.
            • Converte o vídeo inteiro automaticamente até *60 segundos* (até *30 FPS* via *libwebp 1.5* + filtro *3D denoise* + áudio *Opus 48 kHz* sincronizado).
            • Opções: _/ss 5-35_ (recorte de tempo), _/ss parada_ (quadro estático + até 60s de som), _/ss 500kb_ (modo compacto 500 KB).
            • Dica rápida: segure em cima de qualquer mídia (ou álbum) para usar os botões *Figurinha* e *Fig. c/ Som*!
            
            ⚡ *Modo Sob Demanda (0% Bateria em Repouso):*
            • O motor só desperta quando um comando é usado no chat e hiberna automaticamente após o envio.
            
            📏 */limites* — Limites Reais HD do Motor:
            • *Foto (estática):* 512×512 px · máx. *100 KB*
            • *Vídeo / GIF (.webp animado HD):* 512×512 px · até *60s* (até *30 FPS*, *libwebp 1.5*) · máx. *1 MB* (entrada até *64 MB*)
            • *Áudio embutido (.opus 48 kHz VBR):* sincronia sample-accurate até *60s* (64/48/36 kbps adaptativo · limite próprio de *256 KB*)
        """.trimIndent()
    }
}
