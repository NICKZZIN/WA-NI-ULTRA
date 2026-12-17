package com.wmods.wppenhacer.xposed.features.providers

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupWindow
import androidx.annotation.DrawableRes
import androidx.core.view.children
import com.google.android.material.button.MaterialButton
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.ViewHookDispatcher
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener
import com.wmods.wppenhacer.xposed.utils.DesignUtils
import com.wmods.wppenhacer.xposed.utils.ModuleContextWrapper
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import java.lang.ref.WeakReference
import java.util.LinkedHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import com.google.android.material.R as MaterialR

class ContextMenuActionProvider(
    classLoader: ClassLoader,
    xprefs: SharedPreferences
) : Feature(classLoader, xprefs) {

    fun interface Provider {
        fun createAction(
            activity: Activity,
            popupWindow: PopupWindow,
            fMessage: FMessageWpp
        ): ContextMenuAction?
    }

    fun interface MultiProvider {
        fun createActions(
            activity: Activity,
            dismissAction: () -> Unit,
            fMessages: List<FMessageWpp>
        ): List<ContextMenuAction>
    }

    data class ContextMenuAction(
        val title: String,
        @param:DrawableRes val icon: Int = -1,
        val autoDismiss: Boolean = true,
        val onClick: () -> Unit
    )

    companion object {
        private const val TAG_INJECTED = "wae_ctx_actions_injected"
        private const val FIELD_POPUP_FMESSAGES = "wae_popup_fmessages"
        private const val LONG_CLICK_WINDOW_MS = 3_500L

        private val providers = CopyOnWriteArraySet<Provider>()
        private val multiProviders = CopyOnWriteArraySet<MultiProvider>()

        @Volatile
        private var lastLongClickTimeMs: Long = 0L

        @Volatile
        private var lastLongClickMessages: List<FMessageWpp> = emptyList()

        @Volatile
        private var lastLongClickViewRef: WeakReference<View>? = null

        fun register(provider: Provider) {
            providers += provider
        }

        fun unregister(provider: Provider) {
            providers -= provider
        }

        fun registerMulti(provider: MultiProvider) {
            multiProviders += provider
        }

        fun unregisterMulti(provider: MultiProvider) {
            multiProviders -= provider
        }

        private fun hasAnyProviders(): Boolean =
            providers.isNotEmpty() || multiProviders.isNotEmpty()
    }

    override fun doHook() {
        // 1. Track the exact row/item long-pressed by the user (works in Conversation, Album bubbles, and MediaAlbumActivity!)
        runCatching {
            View::class.java.resolve().method {
                name = "performLongClick"
            }.hookAll {
                before {
                    if (!hasAnyProviders()) return@before
                    val v = instance as? View ?: return@before
                    val extracted = extractFMessagesFromViewHierarchy(v)
                    if (extracted.isNotEmpty()) {
                        lastLongClickTimeMs = SystemClock.uptimeMillis()
                        lastLongClickMessages = extracted
                        lastLongClickViewRef = WeakReference(v)
                    }
                }
            }
            View::class.java.resolve().method {
                name = "performHapticFeedback"
            }.hookAll {
                before {
                    if (!hasAnyProviders()) return@before
                    val feedbackConstant = args.firstOrNull() as? Int
                    if (feedbackConstant != null && feedbackConstant != android.view.HapticFeedbackConstants.LONG_PRESS) {
                        return@before
                    }
                    val v = instance as? View ?: return@before
                    if (v is android.widget.EditText) return@before
                    val extracted = extractFMessagesFromViewHierarchy(v)
                    if (extracted.isNotEmpty()) {
                        lastLongClickTimeMs = SystemClock.uptimeMillis()
                        lastLongClickMessages = extracted
                        lastLongClickViewRef = WeakReference(v)
                    }
                }
            }
        }.onFailure { logDebug(it) }

        // 2. Hook standard Conversation PopupWindowMessage constructor
        runCatching {
            val popupWindowMessage = Unobfuscator.loadPopupWindowMessageClass(classLoader)
            popupWindowMessage.resolve().constructor { }.hookAll {
                after {
                    if (!hasAnyProviders()) return@after
                    val mainPopupWindow = instance as? PopupWindow ?: return@after
                    val extracted = resolveFMessagesForPopup(mainPopupWindow, args)
                    if (extracted.isNotEmpty()) {
                        ReflectionUtils.setAdditionalInstanceField(
                            mainPopupWindow,
                            FIELD_POPUP_FMESSAGES,
                            extracted
                        )
                    }
                    val activity = WppCore.getCurrentActivity() ?: return@after
                    val viewGroup = mainPopupWindow.contentView as? ViewGroup ?: return@after
                    if (extracted.isNotEmpty()) {
                        injectIntoReactionsTray(
                            activity = activity,
                            rootView = viewGroup,
                            popupWindow = mainPopupWindow,
                            fMessages = extracted
                        ) {
                            runCatching { mainPopupWindow.dismiss() }
                        }
                    }
                }
            }
        }.onFailure { logDebug(it) }

        // 3. Hook ALL PopupWindows when shown (covers ReactionsTrayPopupWindow inside MediaAlbumActivity & Album bubbles!)
        runCatching {
            PopupWindow::class.java.resolve().method {
                name = "showAtLocation"
            }.hookAll {
                after {
                    handlePopupShown(instance as? PopupWindow, args)
                }
            }
            PopupWindow::class.java.resolve().method {
                name = "showAsDropDown"
            }.hookAll {
                after {
                    handlePopupShown(instance as? PopupWindow, args)
                }
            }
            PopupWindow::class.java.resolve().method {
                name = "dismiss"
            }.hookAll {
                after {
                    val pw = instance as? PopupWindow
                    if (pw != null) {
                        runCatching { ReflectionUtils.setAdditionalInstanceField(pw, FIELD_POPUP_FMESSAGES, null) }
                    }
                    lastLongClickMessages = emptyList()
                    lastLongClickViewRef = null
                }
            }
        }.onFailure { logDebug(it) }

        // 4. Fallback for non-PopupWindow reaction trays (e.g. CoordinatorLayout/Dialog overlay inside Album viewer)
        val reactionsTrayId = Utils.getID("reactions_tray_layout", "id")
        if (reactionsTrayId != 0) {
            ViewHookDispatcher.onAttachedToWindow(this) { view ->
                if (view.id != reactionsTrayId || !hasAnyProviders()) return@onAttachedToWindow
                view.post {
                    if (view !is ViewGroup) return@post
                    if (view.findViewWithTag<View>(TAG_INJECTED) != null) return@post
                    val activity = WppCore.getCurrentActivity() ?: return@post
                    val fMessages = resolveRecentOrActivityFMessages(activity, view)
                    if (fMessages.isEmpty()) return@post
                    injectIntoReactionsTray(
                        activity = activity,
                        rootView = view,
                        popupWindow = null,
                        fMessages = fMessages
                    ) {
                        runCatching { view.visibility = View.GONE }
                    }
                }
            }
        }
    }

    private fun handlePopupShown(popup: PopupWindow?, showArgs: Array<Any?>) {
        if (popup == null || !hasAnyProviders()) return
        val contentView = popup.contentView as? ViewGroup ?: return
        val trayId = Utils.getID("reactions_tray_layout", "id")
        if (trayId == 0) return
        val tray = if (contentView.id == trayId) {
            contentView
        } else {
            contentView.findViewById<ViewGroup>(trayId)
        } ?: return

        if (tray.findViewWithTag<View>(TAG_INJECTED) != null) return
        val activity = WppCore.getCurrentActivity() ?: return
        val fMessages = resolveFMessagesForPopup(popup, showArgs)
        if (fMessages.isEmpty()) return

        injectIntoReactionsTray(
            activity = activity,
            rootView = contentView,
            popupWindow = popup,
            fMessages = fMessages
        ) {
            runCatching { popup.dismiss() }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolveFMessagesForPopup(
        popup: PopupWindow,
        hookArgs: Array<Any?>
    ): List<FMessageWpp> {
        val cached = ReflectionUtils.getAdditionalInstanceField(
            popup,
            FIELD_POPUP_FMESSAGES
        ) as? List<FMessageWpp>
        if (!cached.isNullOrEmpty()) return mergeWithRecentAlbumIfApplicable(cached)

        val found = LinkedHashMap<String, FMessageWpp>()

        // Check constructor / showAtLocation / showAsDropDown arguments
        for (arg in hookArgs) {
            if (arg == null) continue
            extractFMessagesFromObject(arg, found, 0)
            if (arg is View) {
                for (fm in extractFMessagesFromViewHierarchy(arg)) {
                    putFMessage(found, fm)
                }
            } else {
                val argPkg = arg.javaClass.name
                if (!arg.javaClass.isPrimitive &&
                    !argPkg.startsWith("java.") &&
                    !argPkg.startsWith("android.") &&
                    !argPkg.startsWith("androidx.")
                ) {
                    extractFMessagesFromHolderFields(arg, found)
                }
            }
        }

        // Check fields of the PopupWindow subclass itself
        if (found.isEmpty()) {
            extractFMessagesFromHolderFields(popup, found)
        }

        // Check recent long-clicked view (within 3.5s) — crucial for ReactionsTrayPopupWindow in MediaAlbumActivity!
        if (found.isEmpty()) {
            val ageMs = SystemClock.uptimeMillis() - lastLongClickTimeMs
            if (ageMs in 0L..LONG_CLICK_WINDOW_MS && lastLongClickMessages.isNotEmpty()) {
                for (fm in lastLongClickMessages) {
                    putFMessage(found, fm)
                }
            }
        }

        // Fallback: inspect current Activity selected message fields
        if (found.isEmpty()) {
            WppCore.getCurrentActivity()?.let { act ->
                for (fm in extractSelectedFMessagesFromActivity(act)) {
                    putFMessage(found, fm)
                }
            }
        }

        return mergeWithRecentAlbumIfApplicable(found.values.toList())
    }

    private fun resolveRecentOrActivityFMessages(
        activity: Activity,
        trayView: View
    ): List<FMessageWpp> {
        val ageMs = SystemClock.uptimeMillis() - lastLongClickTimeMs
        if (ageMs in 0L..LONG_CLICK_WINDOW_MS && lastLongClickMessages.isNotEmpty()) {
            return lastLongClickMessages
        }
        val fromHierarchy = extractFMessagesFromViewHierarchy(trayView)
        if (fromHierarchy.isNotEmpty()) return fromHierarchy
        return extractSelectedFMessagesFromActivity(activity)
    }

    /**
     * If the user long-pressed an Album bubble in Conversation (`lastLongClickMessages.size > 1`),
     * and the PopupWindow only stored the anchor FMessage of that album, preserve the full album list.
     * Inside `MediaAlbumActivity`, each item row only has 1 FMessage, so `lastLongClickMessages.size == 1`
     * and only that single clicked media item is used.
     */
    private fun mergeWithRecentAlbumIfApplicable(resolved: List<FMessageWpp>): List<FMessageWpp> {
        if (resolved.size == 1) {
            val ageMs = SystemClock.uptimeMillis() - lastLongClickTimeMs
            val recent = lastLongClickMessages
            if (ageMs in 0L..LONG_CLICK_WINDOW_MS && recent.size > 1) {
                val anchorId = resolved[0].key.messageID
                if (anchorId.isNotBlank() && recent.any { it.key.messageID == anchorId }) {
                    return recent
                }
            }
        }
        return resolved
    }

    private fun injectIntoReactionsTray(
        activity: Activity,
        rootView: ViewGroup,
        popupWindow: PopupWindow?,
        fMessages: List<FMessageWpp>,
        dismissAction: () -> Unit
    ) {
        if (fMessages.isEmpty()) return
        val trayId = Utils.getID("reactions_tray_layout", "id")
        if (trayId == 0) return
        val layout = (if (rootView.id == trayId) rootView else rootView.findViewById<View>(trayId))
            as? LinearLayout ?: return
        if (layout.findViewWithTag<View>(TAG_INJECTED) != null) return

        val collectedActions = ArrayList<ContextMenuAction>(4)
        for (mp in multiProviders) {
            try {
                collectedActions.addAll(mp.createActions(activity, dismissAction, fMessages))
            } catch (e: Exception) {
                logDebug(e)
            }
        }
        val primaryFMessage = fMessages.first()
        val effectivePopup = popupWindow ?: PopupWindow(activity)
        for (provider in providers) {
            try {
                val action = provider.createAction(activity, effectivePopup, primaryFMessage) ?: continue
                collectedActions.add(action)
            } catch (e: Exception) {
                logDebug(e)
            }
        }

        if (collectedActions.isEmpty()) return

        // Ensure neither the reactions container nor the PopupWindow clips our second row vertically
        layout.layoutParams?.let { lp ->
            if (lp.height > 0) lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        var parentCursor = layout.parent
        var hops = 0
        while (parentCursor is View && hops < 4) {
            parentCursor.layoutParams?.let { lp ->
                if (lp.height > 0) lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            parentCursor = parentCursor.parent
            hops++
        }
        if (popupWindow != null && popupWindow.height > 0) {
            popupWindow.height = ViewGroup.LayoutParams.WRAP_CONTENT
        }

        val parentItems = layout.children.toList()
        layout.removeAllViews()
        layout.orientation = LinearLayout.VERTICAL

        val emojiRow = LinearLayout(layout.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            parentItems.forEach { child ->
                addView(child)
            }
        }
        layout.addView(emojiRow)

        val buttonLayout = LinearLayout(layout.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(
                Utils.dipToPixels(8f),
                Utils.dipToPixels(2f),
                Utils.dipToPixels(8f),
                Utils.dipToPixels(6f)
            )
        }

        for ((idx, action) in collectedActions.withIndex()) {
            val button = buildActionPill(
                activity = activity,
                action = action,
                addEndMargin = idx < collectedActions.lastIndex,
                onActionClick = {
                    if (action.autoDismiss) {
                        dismissAction()
                    }
                    action.onClick()
                }
            )
            buttonLayout.addView(button)
        }

        val horizontalScroll = HorizontalScrollView(layout.context).apply {
            tag = TAG_INJECTED
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(buttonLayout)
        }
        layout.addView(horizontalScroll)
    }

    private fun buildActionPill(
        activity: Activity,
        action: ContextMenuAction,
        addEndMargin: Boolean,
        onActionClick: () -> Unit
    ): MaterialButton {
        val ctx = ModuleContextWrapper(activity)
        val textColor = DesignUtils.getPrimaryTextColor()
        val strokeColor =
            Color.argb(90, Color.red(textColor), Color.green(textColor), Color.blue(textColor))
        return MaterialButton(
            ctx, null, MaterialR.attr.materialButtonOutlinedStyle
        ).apply {
            text = action.title
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            insetTop = 0
            insetBottom = 0
            setPadding(
                Utils.dipToPixels(11f),
                Utils.dipToPixels(5f),
                Utils.dipToPixels(11f),
                Utils.dipToPixels(5f)
            )
            if (action.icon != -1) {
                setIconResource(action.icon)
                iconSize = Utils.dipToPixels(16f)
                iconPadding = Utils.dipToPixels(5f)
                iconTint = ColorStateList.valueOf(textColor)
            }
            setTextColor(textColor)
            setStrokeColor(ColorStateList.valueOf(strokeColor))
            cornerRadius = Utils.dipToPixels(50f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (addEndMargin) {
                    marginEnd = Utils.dipToPixels(6f)
                }
            }
            setOnClickListener { onActionClick() }
        }
    }

    private fun extractFMessagesFromViewHierarchy(startView: View?): List<FMessageWpp> {
        val collected = LinkedHashMap<String, FMessageWpp>()
        var cur: Any? = startView
        var hops = 0
        while (cur is View && hops < 10) {
            val clsName = cur.javaClass.name
            if (cur is AdapterView<*> ||
                clsName.contains("RecyclerView") ||
                clsName.contains("ViewPager") ||
                cur.id == android.R.id.content
            ) {
                break
            }

            // 1. Check multi-message ConversationRowAlbum getter FIRST (`getFMessages()`)
            val isAlbumRowView = clsName.contains("Album", ignoreCase = true)
            var foundFromAlbumGetter = false
            runCatching {
                val listObj = ReflectionUtils.callMethod(cur, "getFMessages")
                val beforeCount = collected.size
                extractFMessagesFromObject(listObj, collected, 0, allowTwoItemAlbum = true)
                if (collected.size > beforeCount) {
                    foundFromAlbumGetter = true
                }
            }
            if ((foundFromAlbumGetter && collected.size >= 2) || collected.size >= 4) {
                break
            }

            // 2. Check ConversationItemListener bound view map & single-row `getFMessage()`
            val isBoundRow = ConversationItemListener.listItems.containsKey(cur)
            runCatching {
                ConversationItemListener.listItems[cur]?.message?.let { boundFm ->
                    val unwrapped = extractDirectAlbumChildrenFromObject(boundFm.getObject())
                    if (unwrapped.size >= 2) {
                        unwrapped.forEach { putFMessage(collected, it) }
                    } else {
                        putFMessage(collected, boundFm)
                    }
                }
            }
            runCatching {
                val obj = ReflectionUtils.callMethod(cur, "getFMessage")
                extractFMessagesFromObject(obj, collected, 0, allowTwoItemAlbum = true)
            }

            // 3. Check View tag ONLY if still empty
            if (collected.isEmpty()) {
                cur.tag?.let { tagObj ->
                    extractFMessagesFromObject(tagObj, collected, 0, allowTwoItemAlbum = isAlbumRowView)
                }
            }

            // 4. Inspect direct Album `List<FMessage>` fields/getters on the bound row view itself
            // (handles obfuscated `ConversationRowAlbum` for 2-item, 3-item, and 4..100+ item albums without scanning nested delegates!)
            val parentView = cur.parent
            val parentIsList = parentView is AdapterView<*> ||
                (parentView != null && parentView.javaClass.name.contains("RecyclerView"))

            if (collected.size <= 1 && (isBoundRow || parentIsList || isAlbumRowView)) {
                val directAlbumItems = extractDirectAlbumChildrenFromObject(cur)
                if (directAlbumItems.size >= 2) {
                    collected.clear()
                    directAlbumItems.forEach { putFMessage(collected, it) }
                }
            }

            if (collected.isEmpty()) {
                extractFMessagesFromHolderFields(
                    cur,
                    collected,
                    stopAtAndroidView = true,
                    holderDepth = 0,
                    allowTwoItemAlbum = isAlbumRowView
                )
            }
            if (collected.isEmpty()) {
                extractFMessagesFromZeroArgMethods(cur, collected, allowTwoItemAlbum = isAlbumRowView)
            }

            // Stop climbing as soon as we reach the bound message row view or a direct child of ListView/RecyclerView
            if (collected.isNotEmpty() && (isBoundRow || parentIsList)) {
                break
            }

            cur = parentView
            hops++
        }
        return collected.values.toList()
    }

    private fun extractFMessagesFromZeroArgMethods(
        view: View,
        out: MutableMap<String, FMessageWpp>,
        allowTwoItemAlbum: Boolean = false
    ) {
        var cls: Class<*>? = view.javaClass
        var depth = 0
        while (cls != null && cls != View::class.java && cls != ViewGroup::class.java && depth < 10) {
            val pkgName = cls.name
            if (pkgName.startsWith("android.") || pkgName.startsWith("androidx.") || pkgName.startsWith("java.")) {
                break
            }
            for (m in cls.declaredMethods) {
                if (m.parameterCount != 0) continue
                val rType = m.returnType
                if (rType == Void.TYPE || rType.isPrimitive) continue
                val relevant = FMessageWpp.TYPE.isAssignableFrom(rType) ||
                    Collection::class.java.isAssignableFrom(rType)
                if (!relevant) continue
                runCatching {
                    m.isAccessible = true
                    val res = m.invoke(view)
                    extractFMessagesFromObject(res, out, 1, allowTwoItemAlbum = allowTwoItemAlbum)
                }
            }
            cls = cls.superclass
            depth++
        }
    }

    private fun extractSelectedFMessagesFromActivity(activity: Activity): List<FMessageWpp> {
        // Only fall back to Activity fields inside MediaAlbumActivity / single-viewer activities,
        // NEVER scanning ConversationDelegate caches in the main chat!
        if (!activity.javaClass.name.contains("Album", ignoreCase = true)) {
            return emptyList()
        }
        val found = LinkedHashMap<String, FMessageWpp>()
        extractFMessagesFromHolderFields(activity, found, stopAtAndroidView = false)
        return if (found.size == 1) found.values.toList() else emptyList()
    }

    private fun extractFMessagesFromHolderFields(
        holder: Any,
        out: MutableMap<String, FMessageWpp>,
        stopAtAndroidView: Boolean = false,
        holderDepth: Int = 0,
        allowTwoItemAlbum: Boolean = false
    ) {
        if (holderDepth > 1) return
        var cls: Class<*>? = holder.javaClass
        var depth = 0
        while (cls != null && cls != Any::class.java && depth < 12) {
            if (stopAtAndroidView && (cls == View::class.java || cls == ViewGroup::class.java)) {
                break
            }
            val pkgName = cls.name
            if (pkgName.startsWith("android.") || pkgName.startsWith("androidx.") || pkgName.startsWith("java.")) {
                break
            }
            for (field in cls.declaredFields) {
                val fType = field.type
                if (fType.isPrimitive) continue
                val fTypeName = fType.name
                val isDirectOrInterfaceMatch = FMessageWpp.TYPE.isAssignableFrom(fType) ||
                    FMessageWpp.Key.TYPE.isAssignableFrom(fType) ||
                    (fType != Any::class.java && fType.isInterface && fType.isAssignableFrom(FMessageWpp.TYPE))
                // Never inspect Map fields (WhatsApp uses Maps for chat-wide message/view caches, never for an Album list!)
                val isListOrArray = List::class.java.isAssignableFrom(fType) || fType.isArray
                val isNestedWhatsappHolder = holderDepth == 0 &&
                    out.isEmpty() &&
                    !View::class.java.isAssignableFrom(fType) &&
                    !fTypeName.startsWith("java.") &&
                    !fTypeName.startsWith("android.") &&
                    !fTypeName.startsWith("androidx.")

                if (!isDirectOrInterfaceMatch && !isListOrArray && !isNestedWhatsappHolder) continue

                runCatching {
                    field.isAccessible = true
                    val value = field.get(holder) ?: return@runCatching
                    if (isDirectOrInterfaceMatch || isListOrArray) {
                        extractFMessagesFromObject(value, out, 1, allowTwoItemAlbum = allowTwoItemAlbum)
                    } else if (isNestedWhatsappHolder && out.isEmpty()) {
                        extractFMessagesFromHolderFields(
                            value,
                            out,
                            stopAtAndroidView = false,
                            holderDepth = holderDepth + 1,
                            allowTwoItemAlbum = allowTwoItemAlbum
                        )
                    }
                }
            }
            cls = cls.superclass
            depth++
        }
    }

    private fun extractFMessagesFromObject(
        obj: Any?,
        out: MutableMap<String, FMessageWpp>,
        depth: Int,
        allowTwoItemAlbum: Boolean = false
    ) {
        if (obj == null || depth > 2) return
        if (FMessageWpp.TYPE.isInstance(obj)) {
            runCatching {
                val unwrapped = extractDirectAlbumChildrenFromObject(obj)
                if (unwrapped.size >= 2) {
                    unwrapped.forEach { putFMessage(out, it) }
                } else {
                    putFMessage(out, FMessageWpp(obj))
                }
            }
            return
        }
        if (FMessageWpp.Key.TYPE.isInstance(obj)) {
            runCatching {
                FMessageWpp.Key(obj).fMessage?.let { putFMessage(out, it) }
            }
            return
        }
        val minAlbumSize = if (allowTwoItemAlbum) 2 else 4
        when (obj) {
            is List<*> -> {
                if (obj.isEmpty() || obj.size > 160) return
                val wrapped = wrapElementsAsFMessages(obj)
                if (isCoherentAlbumOrSelection(wrapped, minAlbumSize)) {
                    wrapped.forEach { putFMessage(out, it) }
                }
            }
            is Array<*> -> {
                if (obj.isEmpty() || obj.size > 160) return
                val wrapped = wrapElementsAsFMessages(obj.asList())
                if (isCoherentAlbumOrSelection(wrapped, minAlbumSize)) {
                    wrapped.forEach { putFMessage(out, it) }
                }
            }
        }
    }

    /**
     * Inspects ONLY direct non-static `List` / `Array` fields and 0-arg `Collection`-returning methods
     * declared on an `FMessageAlbum` or `ConversationRowAlbum` instance (never traversing nested delegates or Maps).
     * Returns the 2..150 child `FMessageWpp` items if `target` is a genuine WhatsApp Album object/row, or `emptyList()` otherwise.
     */
    private fun extractDirectAlbumChildrenFromObject(target: Any?): List<FMessageWpp> {
        if (target == null) return emptyList()
        var cls: Class<*>? = target.javaClass
        var depth = 0
        while (cls != null && cls != Any::class.java && cls != View::class.java && cls != ViewGroup::class.java && depth < 8) {
            val pkg = cls.name
            if (pkg.startsWith("android.") || pkg.startsWith("androidx.") || pkg.startsWith("java.")) break

            for (f in cls.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val ft = f.type
                if (!Collection::class.java.isAssignableFrom(ft) && !ft.isArray) continue
                val candidate = runCatching {
                    f.isAccessible = true
                    val v = f.get(target) ?: return@runCatching emptyList<FMessageWpp>()
                    when (v) {
                        is Collection<*> -> if (v.size in 2..160) wrapElementsAsFMessages(v) else emptyList()
                        is Array<*> -> if (v.size in 2..160) wrapElementsAsFMessages(v.asList()) else emptyList()
                        else -> emptyList()
                    }
                }.getOrDefault(emptyList())
                if (candidate.size >= 2 && isCoherentAlbumOrSelection(candidate, minAlbumSize = 2)) {
                    return candidate
                }
            }

            for (m in cls.declaredMethods) {
                if (java.lang.reflect.Modifier.isStatic(m.modifiers) || m.parameterCount != 0) continue
                val rt = m.returnType
                if (!Collection::class.java.isAssignableFrom(rt) && !rt.isArray) continue
                val candidate = runCatching {
                    m.isAccessible = true
                    val v = m.invoke(target) ?: return@runCatching emptyList<FMessageWpp>()
                    when (v) {
                        is Collection<*> -> if (v.size in 2..160) wrapElementsAsFMessages(v) else emptyList()
                        is Array<*> -> if (v.size in 2..160) wrapElementsAsFMessages(v.asList()) else emptyList()
                        else -> emptyList()
                    }
                }.getOrDefault(emptyList())
                if (candidate.size >= 2 && isCoherentAlbumOrSelection(candidate, minAlbumSize = 2)) {
                    return candidate
                }
            }

            cls = cls.superclass
            depth++
        }
        return emptyList()
    }

    private fun wrapElementsAsFMessages(items: Iterable<*>): List<FMessageWpp> {
        val nonNull = items.filterNotNull()
        if (nonNull.isEmpty()) return emptyList()
        if (nonNull.all { FMessageWpp.TYPE.isInstance(it) }) {
            return nonNull.mapNotNull { runCatching { FMessageWpp(it) }.getOrNull() }
        }
        if (nonNull.all { FMessageWpp.Key.TYPE.isInstance(it) }) {
            return nonNull.mapNotNull { runCatching { FMessageWpp.Key(it).fMessage }.getOrNull() }
        }
        return emptyList()
    }

    /**
     * Strictly accepts either a single message (`size == 1`) or an actual WhatsApp Album bubble (`size >= minAlbumSize`,
     * supporting 2-item, 3-item, and 4..100+ item albums) from the exact same chat and sender!
     */
    private fun isCoherentAlbumOrSelection(items: List<FMessageWpp>, minAlbumSize: Int = 4): Boolean {
        if (items.isEmpty()) return false
        if (items.size == 1) return true
        if (items.size < minAlbumSize) return false

        val firstKey = runCatching { items.first().key }.getOrNull() ?: return false
        val firstChat = runCatching { firstKey.remoteJid.userRawString }.getOrNull()
        val firstFromMe = firstKey.isFromMe
        val timestamps = ArrayList<Long>(items.size)

        for (fm in items) {
            val k = runCatching { fm.key }.getOrNull() ?: return false
            if (k.isFromMe != firstFromMe) return false
            val chat = runCatching { k.remoteJid.userRawString }.getOrNull()
            if (!firstChat.isNullOrBlank() && !chat.isNullOrBlank() && chat != firstChat) return false
            val mType = fm.mediaType
            if (mType !in setOf(1, 3, 13) && !fm.isMediaFile) return false
            val ts = fm.timeStamp
            if (ts > 0L) {
                timestamps.add(ts)
            }
        }
        if (timestamps.size >= 2) {
            timestamps.sort()
            if ((timestamps.last() - timestamps.first()) > 600_000L) {
                return false
            }
            for (i in 1 until timestamps.size) {
                if ((timestamps[i] - timestamps[i - 1]) > 30_000L) {
                    return false
                }
            }
        }
        return true
    }

    private fun putFMessage(out: MutableMap<String, FMessageWpp>, fm: FMessageWpp) {
        val id = runCatching { fm.key.messageID }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "row_${fm.rowId}_${System.identityHashCode(fm.getObject())}"
        out.putIfAbsent(id, fm)
    }

    override fun getPluginName(): String = "ContextMenuActionProvider"
}
