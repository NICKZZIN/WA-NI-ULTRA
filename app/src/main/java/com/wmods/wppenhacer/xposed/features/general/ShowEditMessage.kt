package com.wmods.wppenhacer.xposed.features.general

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.adapter.MessageAdapter
import com.wmods.wppenhacer.views.NoScrollListView
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.db.MessageHistoryStore
import com.wmods.wppenhacer.xposed.core.db.MessageHistoryStore.MessageItem
import com.wmods.wppenhacer.xposed.core.db.MessageStore
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator.getMethodDescriptor
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator.loadCallerMessageEditMethod
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator.loadGetEditMessageMethod
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator.loadMessageEditMethod
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener.OnConversationItemListener
import com.wmods.wppenhacer.xposed.utils.DesignUtils
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils

class ShowEditMessage(loader: ClassLoader, preferences: SharedPreferences) :
    Feature(loader, preferences) {

    override fun doHook() {
        if (!xprefs.getBoolean("antieditmessages", false)) return

        val onMessageEdit = loadMessageEditMethod(classLoader)
        logDebug(getMethodDescriptor(onMessageEdit))

        val callerMessageEditMethod = loadCallerMessageEditMethod(classLoader)
        logDebug(getMethodDescriptor(callerMessageEditMethod))

        val getEditMessage = loadGetEditMessageMethod(classLoader)
        logDebug(getMethodDescriptor(getEditMessage))

        onMessageEdit.hook {
            before {
                runCatching {
                    val invoked = callerMessageEditMethod.invoke(null, args[0])
                    val timestamp = ReflectionUtils.getLongField(invoked, "A00")
                    val fMessage = FMessageWpp(args[0])
                    var id = fMessage.rowId
                    if (id <= 0L) {
                        val origKey = runCatching { fMessage.originalKey.messageID }.getOrNull()
                        if (!origKey.isNullOrBlank()) {
                            id = MessageStore.getInstance().getIdfromKey(origKey)
                        }
                    }
                    if (id <= 0L) {
                        val msgKey = runCatching { fMessage.key.messageID }.getOrNull()
                        if (!msgKey.isNullOrBlank()) {
                            id = MessageStore.getInstance().getIdfromKey(msgKey)
                        }
                    }
                    var newMessage = fMessage.messageStr
                    if (newMessage == null) {
                        val methods = ReflectionUtils.findAllMethodsUsingFilter(
                            args[0]!!.javaClass
                        ) { method ->
                            method.returnType == String::class.java && ReflectionUtils.isOverridden(
                                method
                            )
                        }
                        for (method in methods) {
                            newMessage = method!!.invoke(args[0]) as String?
                            if (newMessage != null) break
                        }
                    }
                    if (id > 0L && !newMessage.isNullOrBlank()) {
                        MessageHistoryStore.getInstance()
                            .recordEditMessageAsync(id, newMessage!!, timestamp)
                    }
                }.onFailure { logDebug(it) }
            }
        }

        // SQLite-level edit capture for text messages, photo/video captions, and album captions!
        hookSqliteMessageEdits()

        val strEmoji = "\uD83D\uDCDD"

        ConversationItemListener.conversationListeners.add(
            object : OnConversationItemListener() {
                override fun onItemBind(
                    fMessage: FMessageWpp,
                    view: ViewGroup,
                    position: Int,
                    convertView: View?
                ) {
                    val textView =
                        view.findViewById<View?>(Utils.getID("edit_label", "id")) as TextView?
                    if (textView != null) {
                        textView.paint.isUnderlineText = true
                        ensureStickyEditEmoji(textView, strEmoji)
                        val messageId = fMessage.key.messageID
                        val rowId = fMessage.rowId
                        textView.setOnClickListener {
                            if (!ConversationItemListener.isViewBoundToMessage(
                                    view,
                                    messageId
                                )
                            ) return@setOnClickListener
                            resolveEditHistoryWithAlbumFallback(rowId, fMessage) { messages ->
                                if (ConversationItemListener.isViewBoundToMessage(
                                        view,
                                        messageId
                                    )
                                ) {
                                    showBottomDialog(messages)
                                }
                            }
                        }
                    }
                }
            }
        )
    }

    private fun ensureStickyEditEmoji(textView: TextView, emoji: String) {
        val current = textView.text?.toString().orEmpty()
        if (current.isNotBlank() && !current.contains(emoji)) {
            textView.append(emoji)
        }
        val existingWatcher = ReflectionUtils.getAdditionalInstanceField(textView, FIELD_EDIT_LABEL_WATCHER)
        if (existingWatcher != null) return

        // CRITICAL: Hold WeakReference(textView) and store `true` (NOT `watcher`) in `additionalFields`
        // so WeakHashMap never forms a strong value -> watcher -> textView -> Conversation Activity leak!
        val viewRef = java.lang.ref.WeakReference(textView)
        val watcher = object : TextWatcher {
            private var selfUpdating = false
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (selfUpdating || s == null) return
                val tv = viewRef.get() ?: return
                val str = s.toString()
                if (str.isNotBlank() && !str.contains(emoji)) {
                    selfUpdating = true
                    try {
                        s.append(emoji)
                        tv.paint.isUnderlineText = true
                    } finally {
                        selfUpdating = false
                    }
                }
            }
        }
        textView.addTextChangedListener(watcher)
        ReflectionUtils.setAdditionalInstanceField(textView, FIELD_EDIT_LABEL_WATCHER, true)
    }

    private fun hookSqliteMessageEdits() {
        runCatching {
            SQLiteDatabase::class.java.resolve().method {
                name = "updateWithOnConflict"
            }.hookAll {
                before {
                    val db = instance as? SQLiteDatabase ?: return@before
                    val path = db.path ?: return@before
                    if (!path.endsWith("/msgstore.db") || !db.isOpen) return@before
                    val table = args.getOrNull(0) as? String ?: return@before
                    val values = args.getOrNull(1) as? ContentValues ?: return@before
                    val whereClause = args.getOrNull(2) as? String
                    @Suppress("UNCHECKED_CAST")
                    val whereArgs = (args.getOrNull(3) as? Array<*>)
                        ?.map { it?.toString().orEmpty() }
                        ?.toTypedArray()

                    captureBeforeUpdate(db, table, values, whereClause, whereArgs)
                }
            }
        }.onFailure { logDebug(it) }
    }

    private fun captureBeforeUpdate(
        db: SQLiteDatabase,
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?
    ) {
        if (whereClause.isNullOrBlank()) return
        runCatching {
            when (table) {
                "message" -> {
                    if (!values.containsKey("text_data")) return
                    val newText = values.getAsString("text_data")?.trim().orEmpty()
                    if (newText.isEmpty()) return
                    db.rawQuery(
                        "SELECT _id, text_data FROM message WHERE $whereClause LIMIT 5",
                        whereArgs
                    ).use { c ->
                        while (c.moveToNext()) {
                            val rowId = c.getLong(0)
                            val oldText = if (c.isNull(1)) "" else c.getString(1).orEmpty().trim()
                            if (rowId > 0L && oldText.isNotEmpty() && oldText != newText) {
                                MessageHistoryStore.getInstance()
                                    .recordEditTransitionAsync(rowId, oldText, newText, System.currentTimeMillis())
                            }
                        }
                    }
                }
                "message_media" -> {
                    if (!values.containsKey("media_caption")) return
                    val newCap = values.getAsString("media_caption")?.trim().orEmpty()
                    if (newCap.isEmpty()) return
                    db.rawQuery(
                        "SELECT message_row_id, media_caption FROM message_media WHERE $whereClause LIMIT 5",
                        whereArgs
                    ).use { c ->
                        while (c.moveToNext()) {
                            val rowId = c.getLong(0)
                            val oldCap = if (c.isNull(1)) "" else c.getString(1).orEmpty().trim()
                            if (rowId > 0L && oldCap.isNotEmpty() && oldCap != newCap) {
                                MessageHistoryStore.getInstance()
                                    .recordEditTransitionAsync(rowId, oldCap, newCap, System.currentTimeMillis())
                            }
                        }
                    }
                }
            }
        }
    }

    private fun resolveEditHistoryWithAlbumFallback(
        rowId: Long,
        fMessage: FMessageWpp,
        callback: (ArrayList<MessageItem>) -> Unit
    ) {
        Utils.databaseExecutor.execute {
            val store = MessageHistoryStore.getInstance()
            var found = if (rowId > 0L) store.getMessages(rowId) else null

            // If tapped on an Album bubble where another sibling row held the edited caption, check nearby rows
            if (found.isNullOrEmpty() && rowId > 0L) {
                for (delta in -35..35) {
                    if (delta == 0) continue
                    val candidateId = rowId + delta
                    if (candidateId <= 0L) continue
                    val candidateMsgs = store.getMessages(candidateId)
                    if (!candidateMsgs.isNullOrEmpty()) {
                        found = candidateMsgs
                        break
                    }
                }
            }

            // Never show a blank empty black box if the message was edited before the mod recorded it
            val finalMessages = if (!found.isNullOrEmpty()) {
                found
            } else {
                val currentTxt = fMessage.messageStr?.takeIf { it.isNotBlank() }
                    ?: (if (rowId > 0L) MessageStore.getInstance().getCurrentMessageByID(rowId) else "")
                ArrayList<MessageItem>().apply {
                    if (currentTxt.isNotBlank()) {
                        add(MessageItem(rowId, currentTxt, fMessage.timeStamp.coerceAtLeast(0L)))
                    } else {
                        add(MessageItem(rowId, "(Edição anterior à ativação do histórico)", 0L))
                    }
                }
            }

            WppCore.getCurrentActivity()?.runOnUiThread {
                callback(finalMessages)
            }
        }
    }

    companion object {
        private const val FIELD_EDIT_LABEL_WATCHER = "wae_edit_label_watcher"
    }

    @SuppressLint("SetTextI18n")
    private fun showBottomDialog(messages: ArrayList<MessageItem>) {
        WppCore.getCurrentActivity()?.runOnUiThread {
            val ctx = WppCore.getCurrentActivity()
            val dialog = WppCore.createBottomDialog(ctx!!)
            // NestedScrollView
            val nestedScrollView0 = NestedScrollView(ctx, null)
            nestedScrollView0.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            nestedScrollView0.isFillViewport = true
            nestedScrollView0.fitsSystemWindows = true
            // Main Layout
            val linearLayout = LinearLayout(ctx)
            linearLayout.orientation = LinearLayout.VERTICAL
            val layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            linearLayout.fitsSystemWindows = true
            linearLayout.minimumHeight = (Utils.application.resources
                .displayMetrics.heightPixels / 4).also { layoutParams.height = it }
            linearLayout.layoutParams = layoutParams
            val dip = Utils.dipToPixels(20)
            linearLayout.setPadding(dip, dip, dip, 0)
            val bg =
                DesignUtils.createDrawable("rc_dialog_bg", DesignUtils.getPrimarySurfaceColor())
            linearLayout.background = bg

            // Title View
            val titleView = TextView(ctx)
            val layoutParams1 = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            layoutParams1.weight = 1.0f
            layoutParams1.setMargins(0, 0, 0, Utils.dipToPixels(10))
            titleView.layoutParams = layoutParams1
            titleView.textSize = 16.0f
            titleView.setTextColor(DesignUtils.getPrimaryTextColor())
            titleView.setTypeface(null, Typeface.BOLD)
            titleView.setText(R.string.edited_history)

            // List View
            val adapter = MessageAdapter(ctx, messages)
            val listView: ListView = NoScrollListView(ctx)
            val layoutParams2 = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            layoutParams2.weight = 1.0f
            listView.layoutParams = layoutParams2
            listView.adapter = adapter
            val imageView0 = ImageView(ctx)
            val layoutParams4 =
                LinearLayout.LayoutParams(Utils.dipToPixels(70), Utils.dipToPixels(8))
            layoutParams4.gravity = 17
            layoutParams4.setMargins(0, Utils.dipToPixels(5), 0, Utils.dipToPixels(5))
            val bg2 = DesignUtils.createDrawable("rc_dotline_dialog", Color.BLACK)
            imageView0.background = DesignUtils.alphaDrawable(
                bg2,
                DesignUtils.getPrimaryTextColor(),
                33
            )
            imageView0.layoutParams = layoutParams4
            // Button View
            val okButton = Button(ctx)
            val layoutParams3 = LinearLayout.LayoutParams(-1, -2)
            layoutParams3.setMargins(0, Utils.dipToPixels(10), 0, Utils.dipToPixels(10))
            layoutParams3.gravity = 80
            okButton.layoutParams = layoutParams3
            okButton.gravity = 17
            val drawable = DesignUtils.createDrawable("selector_bg", Color.BLACK)
            okButton.background = DesignUtils.alphaDrawable(
                drawable,
                DesignUtils.getPrimaryTextColor(),
                25
            )
            okButton.text = "OK"
            okButton.setOnClickListener { dialog.dismissDialog() }
            linearLayout.addView(imageView0)
            linearLayout.addView(titleView)
            linearLayout.addView(listView)
            linearLayout.addView(okButton)
            nestedScrollView0.addView(linearLayout)
            dialog.setContentView(nestedScrollView0)
            dialog.setCanceledOnTouchOutside(true)
            dialog.showDialog()
        }
    }


    override fun getPluginName(): String {
        return "Show Edit Message"
    }
}
