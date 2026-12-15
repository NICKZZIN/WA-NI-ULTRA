package com.wmods.wppenhacer.xposed.features.privacy

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.ViewHookDispatcher
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.collapseAndHide
import java.util.Collections
import java.util.WeakHashMap

class HideChat(loader: ClassLoader, preferences: SharedPreferences) : Feature(loader, preferences) {

    private val collapsedArchiveViews = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    override fun doHook() {
        if (xprefs.getString("typearchive", "0") == "0") return

        val loadArchiveChatClass = Unobfuscator.loadArchiveChatClass(classLoader)
        val viewField = ReflectionUtils.getFieldByType(loadArchiveChatClass, View::class.java)
            ?: ReflectionUtils.getFieldByExtendType(loadArchiveChatClass, View::class.java)
            ?: return
        viewField.isAccessible = true

        val visibilityMask = 0x0000000C
        ViewHookDispatcher.onSetFlags(this) { view, flags, mask ->
            if ((mask and visibilityMask) == 0) return@onSetFlags flags
            if (!collapsedArchiveViews.containsKey(view)) return@onSetFlags flags
            (flags and visibilityMask.inv()) or View.GONE
        }

        ViewHookDispatcher.onAttachedToWindow(this) { view ->
            if (collapsedArchiveViews.containsKey(view)) {
                collapseArchiveHeaderView(view)
            }
        }

        loadArchiveChatClass.resolve().constructor { }.hookAll {
            after {
                val existingView = runCatching { viewField.get(instance) as? View }.getOrNull()
                val ctx = existingView?.context ?: WppCore.getCurrentActivity() ?: Utils.application
                if (viewField.type.isAssignableFrom(HideView::class.java)) {
                    existingView?.let { collapseArchiveHeaderView(it) }
                    val hideView = HideView(ctx)
                    collapsedArchiveViews[hideView] = true
                    viewField.set(instance, hideView)
                } else if (existingView != null) {
                    collapsedArchiveViews[existingView] = true
                    collapseArchiveHeaderView(existingView)
                }
            }
        }
    }

    private fun collapseArchiveHeaderView(view: View) {
        view.collapseAndHide()
        val p = view.parent as? ViewGroup
        if (p != null && p !is AbsListView && p.childCount == 1) {
            p.setPadding(0, 0, 0, 0)
            p.minimumHeight = 0
            p.layoutParams?.let { lp ->
                if (lp.height != 0) {
                    lp.height = 0
                    p.layoutParams = lp
                }
            }
        }
    }

    override fun getPluginName(): String {
        return "Hide Chats"
    }

    class HideView(context: Context) : View(context) {

        init {
            super.setVisibility(GONE)
            minimumWidth = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            layoutParams = AbsListView.LayoutParams(0, 0)
        }

        override fun setVisibility(visibility: Int) {
            super.setVisibility(GONE)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(0, 0)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            collapseAndHide()
            val p = parent as? ViewGroup
            if (p != null && p !is AbsListView && p.childCount == 1) {
                p.setPadding(0, 0, 0, 0)
                p.minimumHeight = 0
            }
        }
    }
}
