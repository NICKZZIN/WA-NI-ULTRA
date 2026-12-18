package com.wmods.wppenhacer.adapter

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.xposed.core.db.MessageHistoryStore
import com.wmods.wppenhacer.xposed.utils.DesignUtils
import com.wmods.wppenhacer.xposed.utils.Utils

class MessageAdapter(
    context: Context,
    private val items: List<MessageHistoryStore.MessageItem>
) : ArrayAdapter<MessageHistoryStore.MessageItem>(
    context,
    android.R.layout.simple_list_item_2,
    android.R.id.text1,
    items
) {
    override fun getCount(): Int = items.size

    override fun getItem(position: Int): MessageHistoryStore.MessageItem = items[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = super.getView(position, convertView, parent)
        val message = items[position]
        val messageView = row.findViewById<TextView>(android.R.id.text1)
        messageView.textSize = 14f
        messageView.setTextColor(DesignUtils.getPrimaryTextColor())
        messageView.text = formatMessage(position)

        val timestampView = row.findViewById<TextView>(android.R.id.text2)
        timestampView.textSize = 12f
        timestampView.alpha = 0.75f
        timestampView.setTypeface(null, Typeface.ITALIC)
        timestampView.setTextColor(DesignUtils.getPrimaryTextColor())
        timestampView.text = if (message.timestamp == 0L) {
            "(${context.getString(R.string.message_original)})"
        } else {
            "✏️ (${context.getString(R.string.message_edited)}: ${Utils.getDateTimeFromMillis(message.timestamp)})"
        }
        return row
    }

    private fun formatMessage(position: Int): CharSequence {
        val currentText = items[position].message
        if (currentText.isEmpty()) return currentText

        val states = ByteArray(currentText.length)

        // Marca em verde o que foi adicionado/corrigido em relação à versão anterior
        if (position > 0) {
            val prevChunks = EditHistoryDiff.compute(items[position - 1].message, currentText)
            var cursor = 0
            for (chunk in prevChunks) {
                when (chunk.type) {
                    EditHistoryDiff.Type.UNCHANGED -> cursor += chunk.text.length
                    EditHistoryDiff.Type.ADDED -> {
                        val end = (cursor + chunk.text.length).coerceAtMost(currentText.length)
                        for (i in cursor until end) states[i] = STATE_ADDED
                        cursor = end
                    }
                    EditHistoryDiff.Type.REMOVED -> Unit
                }
            }
        }

        // Marca em vermelho riscado o que foi removido/alterado na próxima edição
        if (position < items.lastIndex) {
            val nextChunks = EditHistoryDiff.compute(currentText, items[position + 1].message)
            var cursor = 0
            for (chunk in nextChunks) {
                when (chunk.type) {
                    EditHistoryDiff.Type.UNCHANGED -> cursor += chunk.text.length
                    EditHistoryDiff.Type.REMOVED -> {
                        val end = (cursor + chunk.text.length).coerceAtMost(currentText.length)
                        for (i in cursor until end) states[i] = STATE_REMOVED
                        cursor = end
                    }
                    EditHistoryDiff.Type.ADDED -> Unit
                }
            }
        }

        val builder = SpannableStringBuilder(currentText)
        var i = 0
        while (i < states.size) {
            val state = states[i]
            if (state == STATE_NORMAL) {
                i++
                continue
            }
            var j = i + 1
            while (j < states.size && states[j] == state) j++
            when (state) {
                STATE_REMOVED -> {
                    builder.setSpan(
                        ForegroundColorSpan(COLOR_REMOVED),
                        i,
                        j,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    builder.setSpan(
                        StrikethroughSpan(),
                        i,
                        j,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }

                STATE_ADDED -> {
                    builder.setSpan(
                        ForegroundColorSpan(COLOR_ADDED),
                        i,
                        j,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    builder.setSpan(
                        StyleSpan(Typeface.BOLD),
                        i,
                        j,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            i = j
        }
        return builder
    }

    companion object {
        private const val STATE_NORMAL: Byte = 0
        private const val STATE_ADDED: Byte = 1
        private const val STATE_REMOVED: Byte = 2
        private val COLOR_REMOVED = Color.parseColor("#E53935")
        private val COLOR_ADDED = Color.parseColor("#43A047")
    }
}
