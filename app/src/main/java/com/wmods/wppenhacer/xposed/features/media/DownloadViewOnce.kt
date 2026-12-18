package com.wmods.wppenhacer.xposed.features.media

import android.content.SharedPreferences
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.Toast
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore.viewOnceViewerActivityClass
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp.UserJid
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator.loadViewOnceDownloadMenuMethod
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener
import com.wmods.wppenhacer.xposed.utils.DesignUtils
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import java.io.File
import java.util.concurrent.CompletableFuture

class DownloadViewOnce(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    override fun doHook() {
        if (!xprefs.getBoolean("downloadviewonce", false)) return

        val positionMode = xprefs.getString("downloadviewonce_position", "viewer") ?: "viewer"
        if (positionMode == "bubble") {
            // Botão exclusivo direto na bolha da mídia de visualização única (antes de abrir)
            ConversationItemListener.conversationListeners.add(
                object : ConversationItemListener.OnConversationItemListener() {
                    override fun onItemBind(
                        fMessage: FMessageWpp,
                        view: ViewGroup,
                        position: Int,
                        convertView: View?
                    ) {
                        bindBubbleDownloadButton(fMessage, view)
                    }
                }
            )
            return
        }

        // Botão exclusivo na barra superior da mídia aberta
        val menuMethod = loadViewOnceDownloadMenuMethod(classLoader)
        // Media Activity
        menuMethod.hook {
            after {
                val fmessageObj: Any? = ReflectionUtils.getArg(args, FMessageWpp.TYPE, 0)
                val fMessage = FMessageWpp(fmessageObj)

                // check media is view once
                if (!fMessage.isViewOnce) return@after
                val menu = ReflectionUtils.getArg(args, Menu::class.java, 0)
                val item = menu!!.add(0, 0, 0, R.string.download).setIcon(R.drawable.download)
                item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                item.setOnMenuItemClickListener {
                    CompletableFuture.runAsync {
                        try {
                            val file = fMessage.mediaFile
                            if (file == null || !file.exists()) {
                                Utils.showToast(
                                    Utils.application
                                        .getString(R.string.download_not_available), 1
                                )
                                return@runAsync
                            }
                            downloadFile(fMessage.key.remoteJid, file)
                        } catch (e: Exception) {
                            Utils.showToast(e.message, Toast.LENGTH_LONG)
                        }
                    }
                    true
                }
            }
        }
        // View Once Activity
        viewOnceViewerActivityClass.resolve().firstMethod {
            name = "onCreateOptionsMenu"
            superclass()
            parameters(classLoader.loadClass("android.view.Menu"))
        }.hook {
            after {
                val menu = args[0] as Menu
                val item = menu.add(0, 0, 0, R.string.download).setIcon(R.drawable.download)
                item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                item.setOnMenuItemClickListener {
                    CompletableFuture.runAsync {
                        val keyClass: Class<*> = FMessageWpp.Key.TYPE
                        val fieldType = ReflectionUtils.getFieldByType(
                            instance.javaClass,
                            keyClass
                        )
                        val keyMessageObj =
                            ReflectionUtils.getObjectField(fieldType, instance)
                        val fmessage = FMessageWpp.Key(keyMessageObj).fMessage
                        val file = fmessage?.mediaFile
                        if (file == null || !file.exists()) {
                            Utils.showToast(
                                Utils.application
                                    .getString(R.string.download_not_available), 1
                            )
                            return@runAsync
                        }
                        try {
                            downloadFile(fmessage.key.remoteJid, file)
                        } catch (e: Exception) {
                            Utils.showToast(e.message, Toast.LENGTH_LONG)
                        }
                    }
                    true
                }
            }
        }
    }

    private fun bindBubbleDownloadButton(fMessage: FMessageWpp, rowView: ViewGroup) {
        var button = rowView.findViewWithTag<ImageView>(TAG_VIEW_ONCE_DOWNLOAD_BUTTON)
        if (!fMessage.isViewOnce) {
            button?.visibility = View.GONE
            return
        }

        if (button == null) {
            val dateWrapper =
                rowView.findViewById<ViewGroup>(Utils.getID("date_wrapper", "id")) ?: return
            button = createBubbleDownloadButton(dateWrapper.context)
            attachAboveDateWrapper(dateWrapper, button)
        }

        button.visibility = View.VISIBLE
        button.setColorFilter(DesignUtils.getPrimaryTextColor())
        button.setOnClickListener {
            CompletableFuture.runAsync {
                try {
                    val file = fMessage.mediaFile
                    if (file == null || !file.exists()) {
                        Utils.showToast(
                            Utils.application.getString(R.string.download_not_available),
                            Toast.LENGTH_SHORT
                        )
                        return@runAsync
                    }
                    downloadFile(fMessage.key.remoteJid, file)
                } catch (e: Exception) {
                    Utils.showToast(e.message, Toast.LENGTH_LONG)
                }
            }
        }
    }

    private fun createBubbleDownloadButton(context: android.content.Context): ImageView {
        val padding = Utils.dipToPixels(3)
        return ImageView(context).apply {
            tag = TAG_VIEW_ONCE_DOWNLOAD_BUTTON
            setImageResource(R.drawable.download)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(padding, padding, padding, padding)
            alpha = 0.85f
            isClickable = true
            isFocusable = true
            contentDescription = Utils.application.getString(R.string.download)
            val outValue = TypedValue()
            if (context.theme.resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless,
                    outValue,
                    true
                )
            ) {
                setBackgroundResource(outValue.resourceId)
            }
        }
    }

    private fun attachAboveDateWrapper(dateWrapper: ViewGroup, button: ImageView) {
        val btnSize = Utils.dipToPixels(24)
        val parent = dateWrapper.parent as? ViewGroup ?: return

        when (parent) {
            is FrameLayout -> {
                val lp = FrameLayout.LayoutParams(btnSize, btnSize, Gravity.TOP or Gravity.END).apply {
                    topMargin = Utils.dipToPixels(4)
                    marginEnd = Utils.dipToPixels(6)
                }
                parent.addView(button, lp)
            }

            is RelativeLayout -> {
                val lp = RelativeLayout.LayoutParams(btnSize, btnSize).apply {
                    addRule(RelativeLayout.ALIGN_PARENT_TOP)
                    addRule(RelativeLayout.ALIGN_PARENT_END)
                    topMargin = Utils.dipToPixels(4)
                    marginEnd = Utils.dipToPixels(6)
                }
                parent.addView(button, lp)
            }

            is LinearLayout -> {
                if (parent.orientation == LinearLayout.VERTICAL) {
                    val index = parent.indexOfChild(dateWrapper).coerceAtLeast(0)
                    val lp = LinearLayout.LayoutParams(btnSize, btnSize).apply {
                        gravity = Gravity.END
                        bottomMargin = Utils.dipToPixels(2)
                        marginEnd = Utils.dipToPixels(2)
                    }
                    parent.addView(button, index, lp)
                } else {
                    val index = parent.indexOfChild(dateWrapper)
                    val originalLp = dateWrapper.layoutParams
                    parent.removeView(dateWrapper)
                    val column = LinearLayout(dateWrapper.context).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.END
                        layoutParams = originalLp
                    }
                    val btnLp = LinearLayout.LayoutParams(btnSize, btnSize).apply {
                        gravity = Gravity.END
                        bottomMargin = Utils.dipToPixels(2)
                    }
                    column.addView(button, btnLp)
                    column.addView(
                        dateWrapper,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            gravity = Gravity.END
                        }
                    )
                    parent.addView(column, index.coerceAtLeast(0))
                }
            }

            else -> {
                // Tenta o contêiner pai imediato (ex.: FrameLayout/RelativeLayout da bolha)
                val grandParent = parent.parent as? ViewGroup
                when (grandParent) {
                    is FrameLayout -> {
                        val lp = FrameLayout.LayoutParams(
                            btnSize,
                            btnSize,
                            Gravity.TOP or Gravity.END
                        ).apply {
                            topMargin = Utils.dipToPixels(4)
                            marginEnd = Utils.dipToPixels(6)
                        }
                        grandParent.addView(button, lp)
                    }

                    is RelativeLayout -> {
                        val lp = RelativeLayout.LayoutParams(btnSize, btnSize).apply {
                            addRule(RelativeLayout.ALIGN_PARENT_TOP)
                            addRule(RelativeLayout.ALIGN_PARENT_END)
                            topMargin = Utils.dipToPixels(4)
                            marginEnd = Utils.dipToPixels(6)
                        }
                        grandParent.addView(button, lp)
                    }

                    else -> {
                        val lp = LinearLayout.LayoutParams(btnSize, btnSize).apply {
                            marginEnd = Utils.dipToPixels(4)
                        }
                        dateWrapper.addView(button, 0, lp)
                    }
                }
            }
        }
    }

    override fun getPluginName(): String {
        return "Download View Once"
    }

    companion object {
        private const val TAG_VIEW_ONCE_DOWNLOAD_BUTTON = "view_once_bubble_download_button"

        private fun downloadFile(userJid: UserJid?, file: File) {
            val dest = Utils.getDestination("View Once")
            val fileExtension =
                file.absolutePath.substring(file.absolutePath.lastIndexOf(".") + 1)
            val name = Utils.generateName(userJid!!, fileExtension)
            var savedTo = dest
            val error = Utils.copyFile(file, dest, name) { savedTo = it }
            if (TextUtils.isEmpty(error)) {
                Utils.showToast(
                    Utils.application.getString(R.string.saved_to) + savedTo,
                    Toast.LENGTH_LONG
                )
            } else {
                Utils.showToast(
                    Utils.application
                        .getString(R.string.error_when_saving_try_again) + ":" + error,
                    Toast.LENGTH_LONG
                )
            }
        }
    }
}
