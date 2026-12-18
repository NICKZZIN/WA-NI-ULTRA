package com.wmods.wppenhacer.xposed.features.privacy

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ListView
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.ViewHookDispatcher
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.collapseAndHide
import org.luckypray.dexkit.query.enums.StringMatchType
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

class HideChat(loader: ClassLoader, preferences: SharedPreferences) : Feature(loader, preferences) {

    override fun doHook() {
        if (xprefs.getString("typearchive", "0") == "0") return
        initArchivedRowIds()

        val loadArchiveChatClass = Unobfuscator.loadArchiveChatClass(classLoader)
        val archivePreviewClass = runCatching {
            Unobfuscator.findFirstClassUsingStrings(
                classLoader,
                StringMatchType.Contains,
                "archive/Unsupported mode in ArchivePreviewView:"
            )
        }.getOrNull()

        val allViewFields = ReflectionUtils.findAllFieldsUsingFilter(loadArchiveChatClass) { f ->
            !Modifier.isStatic(f.modifiers) && View::class.java.isAssignableFrom(f.type)
        }.onEach { it.isAccessible = true }

        val visibilityMask = 0x0000000C
        ViewHookDispatcher.onSetFlags(this) { view, flags, mask ->
            if ((mask and visibilityMask) == 0) return@onSetFlags flags
            if (!isArchivedRowView(view, archivePreviewClass)) return@onSetFlags flags
            view.post { collapseArchiveAndWrapper(view) }
            (flags and visibilityMask.inv()) or View.GONE
        }

        ViewHookDispatcher.onAttachedToWindow(this) { view ->
            if (isArchivedRowView(view, archivePreviewClass)) {
                collapseArchiveAndWrapper(view)
            }
        }

        fun neutralizeControllerInstance(controller: Any?) {
            if (controller == null) return
            if (controller is View) {
                collapsedArchiveViews[controller] = true
                collapseArchiveAndWrapper(controller)
            }
            for (vf in allViewFields) {
                val existingView = runCatching { vf.get(controller) as? View }.getOrNull()
                val ctx = existingView?.context ?: WppCore.getCurrentActivity() ?: Utils.application
                if (vf.type.isAssignableFrom(HideView::class.java)) {
                    if (existingView !is HideView) {
                        existingView?.let {
                            collapsedArchiveViews[it] = true
                            collapseArchiveAndWrapper(it)
                        }
                        val hideView = HideView(ctx)
                        collapsedArchiveViews[hideView] = true
                        runCatching { vf.set(controller, hideView) }
                    }
                } else if (existingView != null) {
                    collapsedArchiveViews[existingView] = true
                    collapseArchiveAndWrapper(existingView)
                }
            }
        }

        loadArchiveChatClass.resolve().constructor { }.hookAll {
            after {
                neutralizeControllerInstance(instanceOrNull)
            }
        }

        loadArchiveChatClass.declaredMethods
            .filter { !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers) }
            .forEach { m ->
                runCatching {
                    m.hook {
                        after {
                            neutralizeControllerInstance(instanceOrNull)
                        }
                    }
                }
            }

        // Block HeaderFooterRecyclerViewAdapter from ever adding the Archived Chats header slot!
        runCatching {
            Unobfuscator.loadViewAddSearchBarMethod(classLoader).hook {
                before {
                    val arg0 = args.firstOrNull() ?: return@before
                    if (loadArchiveChatClass.isInstance(arg0) || isArchivedRowView(arg0 as? View, archivePreviewClass)) {
                        result = null
                        return@before
                    }
                    val extracted = extractHeaderViewCandidate(method as Method, arg0)
                    if (extracted != null && containsArchivedViewRecursive(extracted, archivePreviewClass)) {
                        collapsedArchiveViews[extracted] = true
                        collapseArchiveAndWrapper(extracted)
                        result = null
                    }
                }
            }
        }.onFailure { logDebug(it) }

        // Also block ListView.addHeaderView if ConversationsFragment uses ListView headers
        runCatching {
            ListView::class.java.resolve().method {
                name = "addHeaderView"
                parameters(View::class.java, Any::class.java, Boolean::class.javaPrimitiveType!!)
            }.hookAll {
                before {
                    val header = args.firstOrNull() as? View ?: return@before
                    if (containsArchivedViewRecursive(header, archivePreviewClass)) {
                        collapsedArchiveViews[header] = true
                        collapseArchiveAndWrapper(header)
                        result = null
                    }
                }
            }
        }.onFailure { logDebug(it) }
    }

    private fun extractHeaderViewCandidate(method: Method, arg0: Any): View? {
        if (arg0 is View) return arg0
        return runCatching {
            for (f in arg0.javaClass.declaredFields) {
                if (View::class.java.isAssignableFrom(f.type)) {
                    f.isAccessible = true
                    val v = f.get(arg0) as? View
                    if (v != null) return@runCatching v
                }
            }
            val paramType = method.parameterTypes.firstOrNull() ?: return@runCatching null
            val getter = ReflectionUtils.findMethodUsingFilterIfExists(paramType) { m ->
                m.returnType == View::class.java && m.parameterCount <= 1
            } ?: return@runCatching null
            getter.isAccessible = true
            if (getter.parameterCount == 0) {
                getter.invoke(arg0) as? View
            } else {
                val act = WppCore.getCurrentActivity() ?: return@runCatching null
                getter.invoke(arg0, act) as? View
            }
        }.getOrNull()
    }

    private var archivedRowIds: IntArray = IntArray(0)

    private fun initArchivedRowIds() {
        val ids = listOf(
            Utils.getID("archived_row", "id"),
            Utils.getID("archive_row", "id"),
            Utils.getID("conversations_archived_row", "id"),
            Utils.getID("conversations_archive_header", "id")
        ).filter { it > 0 }
        archivedRowIds = ids.toIntArray()
    }

    private fun isArchivedRowView(view: View?, archivePreviewClass: Class<*>?): Boolean {
        if (view == null) return false
        if (view is HideView) return true
        val vid = view.id
        var matchesArchiveId = false
        if (vid > 0) {
            for (id in archivedRowIds) {
                if (vid == id) {
                    matchesArchiveId = true
                    break
                }
            }
        }
        val matchesArchiveClass = (archivePreviewClass != null && archivePreviewClass.isInstance(view)) ||
            (archivePreviewClass == null && view.javaClass.simpleName.let {
                it.contains("ArchivePreview", ignoreCase = true) || it.contains("ArchiveHeader", ignoreCase = true)
            })

        if (matchesArchiveClass || matchesArchiveId) {
            val act = unwrapActivity(view.context)
            if (act == null || !act.javaClass.name.contains("ArchivedConversations", ignoreCase = true)) {
                collapsedArchiveViews[view] = true
                return true
            }
        }
        return collapsedArchiveViews.containsKey(view)
    }

    private fun unwrapActivity(context: Context?): Activity? {
        var ctx = context
        var depth = 0
        while (ctx is ContextWrapper && depth < 12) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
            depth++
        }
        return ctx as? Activity
    }

    private fun containsArchivedViewRecursive(view: View?, archivePreviewClass: Class<*>?): Boolean {
        if (view == null) return false
        if (isArchivedRowView(view, archivePreviewClass)) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsArchivedViewRecursive(view.getChildAt(i), archivePreviewClass)) {
                    return true
                }
            }
        }
        return false
    }

    private fun collapseArchiveAndWrapper(view: View) {
        view.collapseAndHide()
        var curParent = view.parent as? ViewGroup
        var depth = 0
        while (curParent != null && depth < 3) {
            val pName = curParent.javaClass.name
            if (curParent is AbsListView || pName.contains("RecyclerView")) break
            if (curParent.childCount == 1) {
                collapsedArchiveViews[curParent] = true
                curParent.collapseAndHide()
                curParent = curParent.parent as? ViewGroup
                depth++
            } else {
                break
            }
        }
    }

    override fun getPluginName(): String {
        return "Hide Chats"
    }

    companion object {
        val collapsedArchiveViews: MutableMap<View, Boolean> =
            Collections.synchronizedMap(WeakHashMap<View, Boolean>())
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
            var p = parent as? ViewGroup
            var hops = 0
            while (p != null && hops < 2) {
                if (p is AbsListView || p.javaClass.name.contains("RecyclerView")) break
                if (p.childCount == 1) {
                    collapsedArchiveViews[p] = true
                    p.collapseAndHide()
                    p = p.parent as? ViewGroup
                    hops++
                } else {
                    break
                }
            }
        }
    }
}
