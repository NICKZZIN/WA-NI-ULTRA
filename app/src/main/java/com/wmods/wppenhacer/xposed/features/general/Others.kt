package com.wmods.wppenhacer.xposed.features.general

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.BaseBundle
import android.os.Message
import android.os.PowerManager
import android.text.TextUtils
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.widget.AbsListView
import android.widget.FrameLayout
import android.widget.HeaderViewListAdapter
import android.widget.ListView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.listeners.OnMultiClickListener
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.ViewHookDispatcher
import com.wmods.wppenhacer.xposed.core.FeatureLoader
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.components.SharedPreferencesWrapper
import com.wmods.wppenhacer.xposed.core.components.WaContactWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.features.general.PropsHook.Companion.booleans
import com.wmods.wppenhacer.xposed.features.general.PropsHook.Companion.integers
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener
import com.wmods.wppenhacer.xposed.features.privacy.HideChat
import com.wmods.wppenhacer.xposed.utils.AnimationUtil
import com.wmods.wppenhacer.xposed.utils.AudioOpusConverter
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.collapseAndHide
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.luckypray.dexkit.query.enums.StringMatchType
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.Properties
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import kotlin.math.max

class Others(loader: ClassLoader, preferences: SharedPreferences) : Feature(loader, preferences) {

    private lateinit var properties: Properties
    private val hiddenHomeFilterViews =
        Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    override fun doHook() {
        properties = Utils.getProperties(xprefs, "custom_css", "custom_filters")
        val menuWIcons = xprefs.getBoolean("menuwicon", false)
        val newSettings = getNewSettingsVariant()
        val filterChats = xprefs.getString("chatfilter", "2")
        val filterSeen = xprefs.getBoolean("filterseen", false)
        var statusStyle = xprefs.getString("status_style", "0")?.toInt() ?: 0
        val disableMetaAI = xprefs.getBoolean("metaai", false)
        val disableSensorProximity = xprefs.getBoolean("disable_sensor_proximity", false)
        val proximityAudios = xprefs.getBoolean("proximity_audios", false)
        val showOnline = xprefs.getBoolean("showonline", false)
        val floatingMenu = xprefs.getBoolean("floatingmenu", false)
        val filterItems = xprefs.getString("filter_items", null)
        val autonextStatus = xprefs.getBoolean("autonext_status", false)
        val audioType = xprefs.getString("audio_type", "0")?.toInt() ?: 0
        val oldStatus = xprefs.getBoolean("oldstatus", false)
        val igstatus = xprefs.getBoolean("igstatus", false)
        val nativeIgStatus = xprefs.getBoolean("native_igstatus", false)
        val animationEmojis = xprefs.getBoolean("animation_emojis", false)
        val disableDocumentScanner = xprefs.getBoolean("disable_document_scanner", false)
        val disableProfileStatus = xprefs.getBoolean("disable_profile_status", false)
        val disableExpiration = xprefs.getBoolean("disable_expiration", false)
        val disableAd = xprefs.getBoolean("disable_ads", false)

        integers[3877] = if (oldStatus) (if (igstatus) 2 else 0) else 2

        // WhatsApp's own status bar in the chats tab
        booleans[25327] = igstatus && nativeIgStatus

        booleans[18250] = false
        // 11528 gates WhatsApp's "+" add custom list chip in the chat filter row.
        // Only force it off when WAE hides the filter row (#838).
        if (!filterSeen) booleans[11528] = false

        booleans[4497] = menuWIcons
        booleans[4023] = false
        booleans[16250] = false

        if (newSettings == 2) {
            WppCore.homeActivityClass.resolve().firstMethod {
                name = "onCreateOptionsMenu"
                superclass()
                parameters(Menu::class.java)
            }.hook {
                after {
                    val menu = args[0] as Menu
                    val menuItem = menu.findItem(Utils.getID("me_tab_menu_item", "id"))
                    menuItem?.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
            }
        }
        booleans[14862] = newSettings != 0 // WHATS_HAPPENING_SENDING_ENABLED_CODE
        integers[18564] = newSettings // ME_TAB_V2_VARIANTS_CODE

        booleans[2889] = floatingMenu

        // new text composer
        booleans[15708] = true

        // change page id
        booleans[2358] = false

        // disable contact filter
        booleans[7769] = false

        // disable new Media Picker
        booleans[9286] = false

        // Instant Video
        booleans[3354] = true
        booleans[5418] = true
        booleans[9051] = true

        // disable new toolbar
        booleans[11824] = false
        booleans[6481] = false

        // Enable music in Stories
        booleans[13591] = true
        booleans[10024] = true

        // show all status
        booleans[6798] = true

        // auto play emojis settings
        booleans[3575] = animationEmojis
        booleans[9757] = animationEmojis

        // emojis maps
        booleans[10639] = animationEmojis
        booleans[12495] = animationEmojis
        booleans[11066] = animationEmojis

        booleans[7589] = true  // Media select quality
        booleans[6972] = false // Media select quality
        booleans[5625] = true  // Enable option to autodelete channels media

        booleans[8643] = true  // Enable TextStatusComposerActivityV2
//        booleans[3403] = true  // Enable Sticker Suggestion
        booleans[8607] = true  // Enable Dialer keyboard
        booleans[9578] = true  // Enable Privacy Checkup
        integers[8135] = 2  // Call Filters

        // Enable Translate Message
        booleans[9141] = true
        booleans[8925] = true

        booleans[10380] = false // fix crash bug in Settings/Archived
        if (disableDocumentScanner) {
            booleans[10048] = false // ML Kit document scanner in DocumentPicker
        }

        booleans[0x34b9] = true // Enable Select People in call
        booleans[0x351c] = true // Enable new colors style in Text Composer

        // Enable show count until viewed
        booleans[0x2289] = true
        booleans[0x373f] = true

        // add yours in stories
        booleans[0x2ce2] = true
        booleans[0x2ce3] = true

        booleans[0x345a] = true // new edit profile name

        // new stories selection
        booleans[0x32ca] = true
        booleans[0x32cb] = true

        // Send View Once Text
        booleans[30762] = true
        // Schedule Message Native
        booleans[23845] = true

        if (disableMetaAI) {
            SharedPreferencesWrapper.addHook { key, value ->
                if (key == "bonsai_meta_ai_button_setting_enabled") {
                    return@addHook false
                }
                value
            }

            booleans[7413] = false
            booleans[8025] = false
            booleans[6251] = false
            booleans[8026] = false
            booleans[14886] = false
            booleans[16358] = false
            booleans[17382] = false
            booleans[11827] = false
            booleans[10034] = false
            booleans[12048] = false
            booleans[13054] = false
            booleans[14210] = false
            booleans[12595] = false
            booleans[12597] = false
            integers[15535] = 0
        }

        // Whatsapp Status Style
        val retStatusStyle = Unobfuscator.loadStatusStyleMethod(classLoader)
        retStatusStyle.hook {
            replaceAny { statusStyle }
        }
        statusStyle = if (oldStatus) 0 else statusStyle
        integers[9973] = 1
        booleans[6285] = true
        integers[8522] = statusStyle
        integers[8521] = statusStyle

        // Status in Group
        booleans[13956] = true
        booleans[13957] = true

        // new popup menu in chat
        booleans[21541] = false

        hookSearchbar(filterChats)

        if (disableSensorProximity) {
            disableSensorProximity()
        }

        if (proximityAudios) {
            val classes = Unobfuscator.loadProximitySensorListenerClasses(classLoader)
            for (cls in classes) {
                cls.resolve().method {
                    name = "onSensorChanged"
                }.hookAll {
                    replaceUnit { }
                }
            }
        }

        if (filterItems != null && xprefs.getBoolean("custom_filters", true)) {
            filterItems(filterItems)
        }

        if (autonextStatus) {
            autoNextStatus()
        }

        if (audioType > 0) {
            try {
                sendAudioType(audioType)
            } catch (e: Exception) {
                logDebug(e)
            }
        }

        showOnline(showOnline)

        animationList()

        stampCopiedMessage()

        doubleTapReaction()

        alwaysOnline()

        callInfo()

        if (disableProfileStatus) {
            disablePhotoProfileStatus()
        }

        if (disableExpiration) {
            FeatureLoader.disableExpirationVersion(classLoader)
        }

        if (disableAd) {
            disableAds()
        }

        if (!filterSeen) {
            disableHomeFilters()
        }
        collapseHiddenHomeHeaders(filterSeen)

        if (xprefs.getBoolean("disable_swipe_up_in_group", false)) {
            disableSwipeUpInGroup()
        }

    }

    private fun collapseHiddenHomeHeaders(filterSeen: Boolean) {
        val savedHomeNodeBounds = WeakHashMap<View, IntArray>()
        val collapsedHomeHeaderNodes = WeakHashMap<View, Boolean>()
        val monitoredHomeLists = WeakHashMap<ViewGroup, Runnable>()
        val monitoredSwipeCombos = WeakHashMap<ViewGroup, Boolean>()
        val hookedSwipeMeasureClasses = Collections.synchronizedSet(HashSet<Class<*>>())
        val zeroListHeadersByContext = WeakHashMap<Context, View>()
        val setMeasuredDimensionMethod = runCatching {
            View::class.java.getDeclaredMethod(
                "setMeasuredDimension",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
        }.getOrNull()

        val contactRowContainerId = Utils.getID("contact_row_container", "id")
        val swipeRevealContainerId = Utils.getID("conversations_swipe_to_reveal_container", "id")
        val headerComboId = Utils.getID("conversations_swipe_to_reveal_header_combo", "id")
        val lockedHeaderId = Utils.getID("conversations_locked_header", "id")
        val filterRecyclerId = Utils.getID("conversations_swipe_to_reveal_filter_recycler_view", "id")
        val filterStubId = Utils.getID("conversations_swipe_to_reveal_filters_stub", "id")

        fun unwrapHostActivity(ctx: Context?): Activity? {
            var cur = ctx
            var depth = 0
            while (cur is ContextWrapper && depth < 12) {
                if (cur is Activity) return cur
                cur = cur.baseContext
                depth++
            }
            return cur as? Activity
        }

        fun isHomeConversationsContext(view: View): Boolean {
            val act = unwrapHostActivity(view.context) ?: return true
            val actName = act.javaClass.name
            if (actName.contains("ArchivedConversations", ignoreCase = true) ||
                actName.contains("LockedConversations", ignoreCase = true) ||
                actName.contains(".Conversation", ignoreCase = false)
            ) {
                return false
            }
            return true
        }

        fun isListContainer(v: View?): Boolean {
            if (v !is ViewGroup) return false
            return v is AbsListView || v.javaClass.name.contains("RecyclerView")
        }

        fun findConversationsListInside(root: View?): ViewGroup? {
            if (root !is ViewGroup) return null
            root.findViewById<ViewGroup>(android.R.id.list)?.let { if (isListContainer(it)) return it }
            val queue = ArrayDeque<ViewGroup>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (isListContainer(cur)) return cur
                for (i in 0 until cur.childCount) {
                    val c = cur.getChildAt(i)
                    if (c is ViewGroup) queue.add(c)
                }
            }
            return null
        }

        fun obtainZeroHeightListHeader(ctx: Context): View {
            return zeroListHeadersByContext.getOrPut(ctx) {
                object : View(ctx) {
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
                }
            }
        }

        fun isHiddenFilterNode(v: View): Boolean {
            if (filterSeen) return false
            val id = v.id
            return hiddenHomeFilterViews.containsKey(v) ||
                (filterRecyclerId > 0 && id == filterRecyclerId) ||
                (filterStubId > 0 && id == filterStubId)
        }

        fun containsChatRowContainer(v: View?): Boolean {
            if (v == null || contactRowContainerId <= 0) return false
            if (v.id == contactRowContainerId) return true
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    if (v.getChildAt(i)?.id == contactRowContainerId) return true
                }
            }
            return false
        }

        fun hasAnyVisibleLeafContent(v: View?): Boolean {
            if (v == null) return false
            if (v is HideChat.HideView || HideChat.collapsedArchiveViews.containsKey(v) || isHiddenFilterNode(v)) {
                return false
            }
            if (v.tag == "wae_filters" || v.javaClass.simpleName.contains("IGStatus")) {
                return true
            }
            if (v.visibility != View.VISIBLE && !collapsedHomeHeaderNodes.containsKey(v)) {
                return false
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val child = v.getChildAt(i) ?: continue
                    if (hasAnyVisibleLeafContent(child)) return true
                }
                return false
            }
            if (v is ViewStub || v is Space) return false
            if (v.visibility != View.VISIBLE) return false
            if (v.javaClass == View::class.java) return false
            if (v is TextView &&
                v.text.isNullOrBlank() &&
                v.compoundDrawables.all { it == null } &&
                v.compoundDrawablesRelative.all { it == null }
            ) {
                return false
            }
            return true
        }

        fun saveNodeBoundsIfNeeded(box: View) {
            if (!savedHomeNodeBounds.containsKey(box)) {
                val lp = box.layoutParams
                val mlp = lp as? ViewGroup.MarginLayoutParams
                savedHomeNodeBounds[box] = intArrayOf(
                    lp?.width ?: ViewGroup.LayoutParams.MATCH_PARENT,
                    lp?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT,
                    mlp?.leftMargin ?: 0,
                    mlp?.topMargin ?: 0,
                    mlp?.rightMargin ?: 0,
                    mlp?.bottomMargin ?: 0,
                    box.minimumHeight,
                    box.paddingLeft,
                    box.paddingTop,
                    box.paddingRight,
                    box.paddingBottom,
                    if (box is FrameLayout && box.measureAllChildren) 1 else 0
                )
            }
        }

        fun collapseHeaderTreeToZero(node: View): Boolean {
            var mutated = false
            saveNodeBoundsIfNeeded(node)

            if (node is FrameLayout && node.measureAllChildren) {
                node.measureAllChildren = false
                mutated = true
            }
            if (node is ViewGroup) {
                if (node.visibility != View.GONE) {
                    collapsedHomeHeaderNodes[node] = true
                    node.visibility = View.GONE
                    mutated = true
                } else {
                    collapsedHomeHeaderNodes.putIfAbsent(node, false)
                }
            }
            if (node.minimumHeight != 0) {
                node.minimumHeight = 0
                mutated = true
            }
            if (node.paddingTop != 0 || node.paddingBottom != 0 || node.paddingLeft != 0 || node.paddingRight != 0) {
                node.setPadding(0, 0, 0, 0)
                mutated = true
            }
            node.layoutParams?.let { lp ->
                var lpChanged = false
                if (lp.height != 0) {
                    lp.height = 0
                    lpChanged = true
                }
                if (lp is ViewGroup.MarginLayoutParams &&
                    (lp.topMargin != 0 || lp.bottomMargin != 0 || lp.leftMargin != 0 || lp.rightMargin != 0)
                ) {
                    lp.setMargins(0, 0, 0, 0)
                    lpChanged = true
                }
                if (lpChanged) {
                    node.layoutParams = lp
                    mutated = true
                }
            }
            if (node is ViewGroup) {
                for (i in 0 until node.childCount) {
                    val child = node.getChildAt(i) ?: continue
                    if (child is ViewGroup) {
                        if (collapseHeaderTreeToZero(child)) {
                            mutated = true
                        }
                    }
                }
            }
            return mutated
        }

        fun restoreHeaderTree(node: View): Boolean {
            var mutated = false
            val hidVisibilityByUs = collapsedHomeHeaderNodes.remove(node)
            if (hidVisibilityByUs == true && node.visibility == View.GONE) {
                node.visibility = View.VISIBLE
                mutated = true
            }
            val saved = savedHomeNodeBounds[node]
            if (saved != null) {
                if (node is FrameLayout && (saved[11] == 1) != node.measureAllChildren) {
                    node.measureAllChildren = saved[11] == 1
                }
                if (node.minimumHeight != saved[6]) {
                    node.minimumHeight = saved[6]
                    mutated = true
                }
                if (node.paddingLeft != saved[7] || node.paddingTop != saved[8] ||
                    node.paddingRight != saved[9] || node.paddingBottom != saved[10]
                ) {
                    node.setPadding(saved[7], saved[8], saved[9], saved[10])
                    mutated = true
                }
                node.layoutParams?.let { lp ->
                    var lpChanged = false
                    if ((lp.height == 0 && saved[1] != 0) || (lp.width == 0 && saved[0] != 0)) {
                        lp.width = saved[0]
                        lp.height = saved[1]
                        lpChanged = true
                    }
                    if (lp is ViewGroup.MarginLayoutParams) {
                        if (lp.leftMargin != saved[2] || lp.topMargin != saved[3] ||
                            lp.rightMargin != saved[4] || lp.bottomMargin != saved[5]
                        ) {
                            lp.setMargins(saved[2], saved[3], saved[4], saved[5])
                            lpChanged = true
                        }
                    }
                    if (lpChanged) {
                        node.layoutParams = lp
                        mutated = true
                    }
                }
            }
            if (node is ViewGroup) {
                for (i in 0 until node.childCount) {
                    val child = node.getChildAt(i) ?: continue
                    if (child is ViewGroup && !isHiddenFilterNode(child)) {
                        if (restoreHeaderTree(child)) {
                            mutated = true
                        }
                    }
                }
            }
            return mutated
        }

        fun collapseEmptySubContainers(group: ViewGroup, depth: Int = 0): Boolean {
            if (depth > 4) return false
            if (group.tag == "wae_filters" || group.javaClass.simpleName.contains("IGStatus")) return false
            var mutated = false
            for (i in 0 until group.childCount) {
                val sub = group.getChildAt(i) ?: continue
                if (sub !is ViewGroup) continue
                if (containsChatRowContainer(sub)) continue
                if (sub.tag == "wae_filters" || sub.javaClass.simpleName.contains("IGStatus")) continue
                if (!hasAnyVisibleLeafContent(sub)) {
                    if (collapseHeaderTreeToZero(sub)) mutated = true
                } else {
                    if (collapseEmptySubContainers(sub, depth + 1)) mutated = true
                }
            }
            return mutated
        }

        fun computeSwipeComboNaturalHeight(combo: ViewGroup): Int {
            var total = 0
            for (i in 0 until combo.childCount) {
                val child = combo.getChildAt(i) ?: continue
                if (child.visibility != View.VISIBLE) continue
                if (isHiddenFilterNode(child)) continue
                if (!hasAnyVisibleLeafContent(child)) continue
                val h = if (child.height > 0) child.height else child.measuredHeight
                if (h <= 0) return 0
                val mlp = child.layoutParams as? ViewGroup.MarginLayoutParams
                total += h + (mlp?.topMargin ?: 0) + (mlp?.bottomMargin ?: 0)
            }
            if (total <= 0) return 0
            return total + combo.paddingTop
        }

        fun hookSwipeWrapperMeasureIfNeeded(wrapper: ViewGroup) {
            if (filterSeen || setMeasuredDimensionMethod == null || headerComboId <= 0) return
            val cls = wrapper.javaClass
            val clsName = cls.name
            if (clsName.startsWith("android.") || clsName.startsWith("androidx.")) return
            if (!hookedSwipeMeasureClasses.add(cls)) return
            runCatching {
                val onMeasureMethod = cls.resolve().optional(silent = true).firstMethodOrNull {
                    name = "onMeasure"
                    parameters(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
                } ?: return@runCatching
                onMeasureMethod.hook {
                    after {
                        val v = instance as? ViewGroup ?: return@after
                        val combo = v.findViewById<ViewGroup>(headerComboId) ?: return@after
                        val naturalH = computeSwipeComboNaturalHeight(combo)
                        if (naturalH > 0 && v.measuredHeight > naturalH) {
                            runCatching {
                                setMeasuredDimensionMethod.invoke(v, v.measuredWidth, naturalH)
                            }
                        }
                    }
                }
                wrapper.requestLayout()
            }.onFailure { logDebug(it) }
        }

        fun clampSwipeRevealHeaderHeight(combo: ViewGroup): Boolean {
            if (filterSeen) return false
            if (!monitoredSwipeCombos.containsKey(combo)) {
                monitoredSwipeCombos[combo] = true
                combo.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
                    val vg = v as? ViewGroup ?: return@addOnLayoutChangeListener
                    val naturalH = computeSwipeComboNaturalHeight(vg)
                    if (naturalH > 0 && (bottom - top) > naturalH) {
                        vg.post { clampSwipeRevealHeaderHeight(vg) }
                    }
                }
            }

            val targetMaxHeight = computeSwipeComboNaturalHeight(combo)
            if (targetMaxHeight <= 0) return false

            var mutated = false
            var cur: View? = combo
            var hops = 0
            while (cur != null && hops < 4) {
                if (isListContainer(cur)) break
                val parent = cur.parent as? View
                val isListDirectSlot = parent != null && isListContainer(parent)
                if (cur is ViewGroup && cur !== combo) {
                    hookSwipeWrapperMeasureIfNeeded(cur)
                }
                if (cur.minimumHeight > targetMaxHeight) {
                    cur.minimumHeight = 0
                    mutated = true
                }
                if (cur.paddingBottom > 0 && cur.height > targetMaxHeight) {
                    cur.setPadding(cur.paddingLeft, cur.paddingTop, cur.paddingRight, 0)
                    mutated = true
                }
                cur.layoutParams?.let { lp ->
                    if (lp.height > targetMaxHeight) {
                        lp.height = if (isListDirectSlot || cur === combo) {
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        } else {
                            targetMaxHeight
                        }
                        cur.layoutParams = lp
                        mutated = true
                    } else if (!isListDirectSlot && lp.height == ViewGroup.LayoutParams.MATCH_PARENT && cur.height > targetMaxHeight) {
                        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        cur.layoutParams = lp
                        mutated = true
                    }
                }
                if (isListDirectSlot || parent == null) break
                cur = parent
                hops++
            }
            if (mutated) {
                combo.requestLayout()
            }
            return mutated
        }

        fun syncTrackedHomeHeader(headerView: View): Boolean {
            if (containsChatRowContainer(headerView)) return false
            val hasContent = hasAnyVisibleLeafContent(headerView)
            if (!hasContent) {
                var changed = collapseHeaderTreeToZero(headerView)
                val p = headerView.parent as? ViewGroup
                if (p != null && !isListContainer(p) && p.childCount == 1) {
                    if (collapseHeaderTreeToZero(p)) changed = true
                }
                return changed
            } else {
                var changed = false
                if (collapsedHomeHeaderNodes.containsKey(headerView) || savedHomeNodeBounds.containsKey(headerView)) {
                    if (restoreHeaderTree(headerView)) changed = true
                }
                if (headerView is ViewGroup) {
                    if (collapseEmptySubContainers(headerView)) changed = true
                    if (!filterSeen && headerComboId > 0) {
                        val combo = if (headerView.id == headerComboId) {
                            headerView
                        } else {
                            headerView.findViewById<ViewGroup>(headerComboId)
                        }
                        if (combo != null && clampSwipeRevealHeaderHeight(combo)) {
                            changed = true
                        }
                    }
                }
                return changed
            }
        }

        /**
         * Only inspects the top header slots BEFORE the first chat row (`contact_row_container`),
         * capped at 6 children — never iterating over the full chat list!
         */
        fun syncTopHeadersInHomeList(listGroup: ViewGroup) {
            if (!listGroup.isAttachedToWindow) return
            val limit = minOf(listGroup.childCount, 6)
            for (i in 0 until limit) {
                val itemView = listGroup.getChildAt(i) ?: continue
                if (containsChatRowContainer(itemView)) break
                syncTrackedHomeHeader(itemView)
            }
        }

        fun scheduleHomeListSync(listGroup: ViewGroup?) {
            if (listGroup == null || !isHomeConversationsContext(listGroup)) return
            val existing = monitoredHomeLists[listGroup]
            if (existing != null) {
                listGroup.removeCallbacks(existing)
                listGroup.post(existing)
                return
            }
            val syncTask = Runnable { syncTopHeadersInHomeList(listGroup) }
            monitoredHomeLists[listGroup] = syncTask

            // Lightweight hierarchy listener: only fires when a child is added/removed (NEVER on scroll/draw/typing!)
            val prevListener = runCatching {
                val f = ViewGroup::class.java.getDeclaredField("mOnHierarchyChangeListener").apply {
                    isAccessible = true
                }
                f.get(listGroup) as? ViewGroup.OnHierarchyChangeListener
            }.getOrNull()

            listGroup.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View?, child: View?) {
                    prevListener?.onChildViewAdded(parent, child)
                    if (child != null && !containsChatRowContainer(child)) {
                        listGroup.removeCallbacks(syncTask)
                        listGroup.post(syncTask)
                    }
                }

                override fun onChildViewRemoved(parent: View?, child: View?) {
                    prevListener?.onChildViewRemoved(parent, child)
                }
            })

            listGroup.post(syncTask)
        }

        fun findEnclosingHomeList(view: View?): ViewGroup? {
            var cur: Any? = view?.parent
            var hops = 0
            while (cur is View && hops < 6) {
                if (isListContainer(cur)) return cur as ViewGroup
                cur = cur.parent
                hops++
            }
            return null
        }

        // 1. Hook ConversationsFragment.onCreateView to attach lightweight monitor onto the Home Conversations list
        runCatching {
            val archivedFragmentClass = runCatching {
                Unobfuscator.findFirstClassUsingName(
                    classLoader,
                    StringMatchType.EndsWith,
                    ".ArchivedConversationsFragment"
                )
            }.getOrNull()
            Unobfuscator.loadGetViewConversationMethod(classLoader).hook {
                after {
                    if (archivedFragmentClass != null && archivedFragmentClass.isInstance(instanceOrNull)) return@after
                    val rootView = result as? ViewGroup ?: return@after
                    findConversationsListInside(rootView)?.let { listGroup ->
                        scheduleHomeListSync(listGroup)
                    }
                }
            }
        }.onFailure { logDebug(it) }

        // 2. Handle ListView + HeaderViewListAdapter headers on HomeActivity
        runCatching {
            ListView::class.java.resolve().method {
                name = "addHeaderView"
                parameters(View::class.java, Any::class.java, Boolean::class.javaPrimitiveType!!)
            }.hookAll {
                before {
                    val lv = instance as? ViewGroup ?: return@before
                    if (lv.javaClass.name.contains("conversation.ConversationListView")) return@before
                    scheduleHomeListSync(lv)
                }
            }

            HeaderViewListAdapter::class.java.resolve().method {
                name = "getView"
                parameters(Int::class.javaPrimitiveType!!, View::class.java, ViewGroup::class.java)
            }.hookAll {
                after {
                    val parent = args.getOrNull(2) as? ViewGroup ?: return@after
                    if (parent.javaClass.name.contains("conversation.ConversationListView")) return@after
                    val adapter = instance as? HeaderViewListAdapter ?: return@after
                    val pos = args.getOrNull(0) as? Int ?: return@after
                    if (pos < adapter.headersCount) {
                        val headerView = result as? View ?: return@after
                        if (!hasAnyVisibleLeafContent(headerView)) {
                            collapseHeaderTreeToZero(headerView)
                            result = obtainZeroHeightListHeader(headerView.context)
                        }
                    }
                }
            }
        }.onFailure { logDebug(it) }

        // 3. O(1) ID-gated live discovery — zero work on chat/typing/unrelated views!
        val visibilityMask = 0x0000000C
        ViewHookDispatcher.onAttachedToWindow(this) { view ->
            val vid = view.id
            if (vid <= 0) return@onAttachedToWindow
            if ((contactRowContainerId > 0 && vid == contactRowContainerId) ||
                (swipeRevealContainerId > 0 && vid == swipeRevealContainerId) ||
                (headerComboId > 0 && vid == headerComboId) ||
                (lockedHeaderId > 0 && vid == lockedHeaderId)
            ) {
                findEnclosingHomeList(view)?.let { scheduleHomeListSync(it) }
            }
        }
        ViewHookDispatcher.onSetFlags(this) { view, flags, mask ->
            if ((mask and visibilityMask) != 0) {
                val vid = view.id
                if ((swipeRevealContainerId > 0 && vid == swipeRevealContainerId) ||
                    (headerComboId > 0 && vid == headerComboId) ||
                    (lockedHeaderId > 0 && vid == lockedHeaderId) ||
                    isHiddenFilterNode(view)
                ) {
                    findEnclosingHomeList(view)?.let { scheduleHomeListSync(it) }
                }
            }
            flags
        }
    }

    private fun extractViewHolderItemView(holder: Any): View? {
        return runCatching {
            var cls: Class<*>? = holder.javaClass
            while (cls != null && cls != Any::class.java) {
                for (f in cls.declaredFields) {
                    if (f.type == View::class.java && Modifier.isFinal(f.modifiers) && !Modifier.isStatic(f.modifiers)) {
                        f.isAccessible = true
                        (f.get(holder) as? View)?.let { return@runCatching it }
                    }
                }
                cls = cls.superclass
            }
            null
        }.getOrNull()
    }


    private fun disableSwipeUpInGroup() {
        Unobfuscator.loadSwipeUpInGroupMethod(classLoader).hook {
            before {
                result = ReflectionUtils.getDefaultValue((method as Method).returnType)
            }
        }
    }

    private fun getNewSettingsVariant(): Int {
        val type = xprefs.getString("configui_mode", "-1")?.toInt() ?: -1
        return if (type != -1) {
            type
        } else {
            if (xprefs.getBoolean("novaconfig", false)) 2 else 0
        }
    }

    private fun disableHomeFilters() {
        val filterRecyclerId = Utils.getID("conversations_swipe_to_reveal_filter_recycler_view", "id")
        val filterStubId = Utils.getID("conversations_swipe_to_reveal_filters_stub", "id")
        val swipeHeaderClass = runCatching { Unobfuscator.getFilterView(classLoader) }.getOrNull()
        val savedHeaderMetrics = Collections.synchronizedMap(WeakHashMap<ViewGroup, IntArray>())

        fun isFilterElement(v: View): Boolean {
            val id = v.id
            return hiddenHomeFilterViews.containsKey(v) ||
                (filterRecyclerId > 0 && id == filterRecyclerId) ||
                (filterStubId > 0 && id == filterStubId)
        }

        fun isFilterOnlySubtree(v: View): Boolean {
            if (isFilterElement(v)) return true
            if (v.visibility != View.VISIBLE) return true
            if (v !is ViewGroup) return false
            if (v.tag == "wae_filters" || v.javaClass.simpleName.contains("IGStatus")) return false
            var sawFilter = false
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                if (isFilterElement(c)) {
                    sawFilter = true
                    continue
                }
                if (c.visibility == View.VISIBLE) {
                    if (c is ViewGroup && isFilterOnlySubtree(c)) {
                        sawFilter = true
                    } else {
                        return false
                    }
                }
            }
            return sawFilter
        }

        fun syncSwipeHeaderGroup(headerGroup: ViewGroup) {
            if (headerGroup.findViewWithTag<View>("wae_filters") != null) return
            var hasVisibleNonFilterChild = false
            for (i in 0 until headerGroup.childCount) {
                val child = headerGroup.getChildAt(i) ?: continue
                if (isFilterElement(child) || (child is ViewGroup && isFilterOnlySubtree(child))) {
                    if (child.visibility != View.GONE || child.layoutParams?.height != 0) {
                        child.collapseAndHide()
                    }
                    continue
                }
                if (child.visibility == View.VISIBLE) {
                    hasVisibleNonFilterChild = true
                }
            }

            if (!hasVisibleNonFilterChild) {
                if (!savedHeaderMetrics.containsKey(headerGroup)) {
                    savedHeaderMetrics[headerGroup] = intArrayOf(
                        headerGroup.paddingLeft,
                        headerGroup.paddingTop,
                        headerGroup.paddingRight,
                        headerGroup.paddingBottom,
                        headerGroup.minimumHeight
                    )
                }
                headerGroup.setPadding(0, 0, 0, 0)
                headerGroup.minimumHeight = 0
                headerGroup.layoutParams?.let { lp ->
                    if (lp.height != 0) {
                        lp.height = 0
                        headerGroup.layoutParams = lp
                    }
                }
            } else {
                val saved = savedHeaderMetrics[headerGroup]
                if (saved != null) {
                    headerGroup.setPadding(saved[0], saved[1], saved[2], saved[3])
                    headerGroup.minimumHeight = saved[4]
                }
                headerGroup.layoutParams?.let { lp ->
                    if (lp.height == 0) {
                        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        headerGroup.layoutParams = lp
                    }
                }
            }
        }

        fun findEnclosingSwipeHeader(v: View?): ViewGroup? {
            if (v == null || swipeHeaderClass == null) return null
            var cur: Any? = v
            var hops = 0
            while (cur is View && hops < 4) {
                if (swipeHeaderClass.isInstance(cur)) return cur as? ViewGroup
                cur = cur.parent
                hops++
            }
            return null
        }

        fun collapseFilterTarget(filterView: View) {
            hiddenHomeFilterViews[filterView] = true
            filterView.collapseAndHide()
            if (filterRecyclerId > 0) {
                filterView.findViewById<View>(filterRecyclerId)?.let { inner ->
                    hiddenHomeFilterViews[inner] = true
                    inner.collapseAndHide()
                }
            }
            val enclosingHeader = findEnclosingSwipeHeader(filterView)
            // Collapse any empty intermediate wrapper ViewGroups between filterView and swipeHeader
            var ancestor = filterView.parent as? ViewGroup
            var hops = 0
            while (ancestor != null && ancestor !== enclosingHeader && hops < 3) {
                if (ancestor is AbsListView || ancestor.javaClass.name.contains("RecyclerView")) break
                if (isFilterOnlySubtree(ancestor)) {
                    hiddenHomeFilterViews[ancestor] = true
                    ancestor.collapseAndHide()
                } else {
                    break
                }
                ancestor = ancestor.parent as? ViewGroup
                hops++
            }
            enclosingHeader?.let { header ->
                syncSwipeHeaderGroup(header)
            }
        }

        runCatching {
            Unobfuscator.loadChatFilterViewMethod(classLoader).hook {
                after {
                    val filterView = args.firstOrNull { it is View } as? View
                        ?: (instanceOrNull as? View)
                        ?: return@after
                    collapseFilterTarget(filterView)
                }
            }
        }.onFailure { logDebug(it) }

        val visibilityMask = 0x0000000C
        ViewHookDispatcher.onAttachedToWindow(this) { view ->
            if (isFilterElement(view)) {
                collapseFilterTarget(view)
            } else if (swipeHeaderClass != null && swipeHeaderClass.isInstance(view)) {
                (view as? ViewGroup)?.let { syncSwipeHeaderGroup(it) }
            }
        }

        ViewHookDispatcher.onSetFlags(this) { view, flags, mask ->
            if ((mask and visibilityMask) == 0) return@onSetFlags flags
            if (isFilterElement(view)) {
                view.post { findEnclosingSwipeHeader(view)?.let { syncSwipeHeaderGroup(it) } }
                return@onSetFlags (flags and visibilityMask.inv()) or View.GONE
            }
            if (swipeHeaderClass != null) {
                val p = view.parent
                if (p is ViewGroup && swipeHeaderClass.isInstance(p)) {
                    p.post { syncSwipeHeaderGroup(p) }
                }
            }
            flags
        }

        val filterDimenId = try {
            Unobfuscator.loadFilterDimenId(classLoader)
        } catch (e: Throwable) {
            logDebug(e)
            return
        }

        try {
            Unobfuscator.loadConversationsHeightMethod(classLoader).hook {
                after {
                    val context = Utils.application
                    if (filterDimenId != 0) {
                        val filterViewHeight =
                            context.resources.getDimensionPixelSize(filterDimenId)
                        val originalHeight = result as Int
                        result = max(originalHeight - filterViewHeight, 0)
                    }
                }
            }
        } catch (e: Throwable) {
            logDebug(e)
        }
    }

    private fun disableAds() {
        booleans[22904] = true
        booleans[14306] = false
        try {
            val loadAd = Unobfuscator.loadAdVerifyMethod(classLoader)
            loadAd.hook {
                before {
                    val enumParam = args[0] as Enum<*>
                    if (enumParam.name == "WAMO") {
                        val retClass = (method as Method).returnType as Class<out Enum<*>>
                        val pauseEnum = java.lang.Enum.valueOf(retClass, "PAUSED")
                        result = pauseEnum
                    }
                }
            }
        } catch (e: Throwable) {
            logDebug(e)
        }
    }

    private fun disablePhotoProfileStatus() {
        val statusDataClass = Unobfuscator.loadStatusDataClass(classLoader)
        val statusProfileMethod = Unobfuscator.loadStatusProfileMethod(classLoader)
        val photoProfileClass = Unobfuscator.findFirstClassUsingName(
            classLoader,
            StringMatchType.EndsWith,
            ".WDSProfilePhoto"
        )
        val isCalledFromProfileStatus = ThreadLocal<Boolean>()

        statusProfileMethod.hook {
            before {
                isCalledFromProfileStatus.set(true)
            }
            after {
                isCalledFromProfileStatus.set(false)
            }
        }

        val methods = ReflectionUtils.findAllMethodsUsingFilter(statusDataClass) {
            it.parameterCount == 0 && it.returnType == Boolean::class.javaPrimitiveType
        }

        methods.forEach {
            it.hook {
                after {
                    if (isCalledFromProfileStatus.get() ?: false)
                        result = false
                }
            }
        }

        photoProfileClass.resolve().method {
            name = "setStatusIndicatorEnabled"
        }.hookAll {
            before {
                if (args[0] as Boolean) {
                    result = null
                }
            }
        }
    }

    private fun disableSensorProximity() {
        PowerManager::class.java.resolve().method {
            name = "newWakeLock"
        }.hookAll {
            before {
                if (args[0] == PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) {
                    result = null
                }
            }
        }
    }

    private fun callInfo() {
        if (!xprefs.getBoolean("call_info", false)) return

        val clsCallEventCallback = Unobfuscator.findFirstClassUsingName(
            classLoader,
            StringMatchType.EndsWith,
            "VoiceServiceEventCallback"
        )
        val clsWamCall =
            Unobfuscator.findFirstClassUsingName(classLoader, StringMatchType.EndsWith, "WamCall")

        clsCallEventCallback.resolve().method {
            name = "fieldstatsReady"
        }.hookAll {
            before {
                if (clsWamCall.isInstance(args[0])) {

                    val callinfo =
                        ReflectionUtils.callMethod(instance, "getCallInfo") ?: return@before
                    val userJid =
                        FMessageWpp.UserJid(ReflectionUtils.callMethod(callinfo, "getPeerJid"))
                    if (userJid.isNull) return@before
                    CompletableFuture.runAsync {
                        try {
                            showCallInformation(args[0]!!, userJid)
                        } catch (e: Exception) {
                            logDebug(e)
                        }
                    }
                }
            }
        }
    }

    private fun showCallInformation(wamCall: Any, userJid: FMessageWpp.UserJid) {
        if (userJid.isGroup) return
        val sb = StringBuilder()
        val contact = WppCore.getContactName(userJid)
        val number = userJid.phoneNumber
        if (!TextUtils.isEmpty(contact))
            sb.append(String.format(Utils.application.getString(R.string.contact_s), contact))
                .append("\n")
        sb.append(String.format(Utils.application.getString(R.string.phone_number_s), number))
            .append("\n")

        val ip = ReflectionUtils.getObjectField(wamCall, "callPeerIpStr") as String?
        if (ip != null) {
            val client = OkHttpClient.Builder().build()
            val url = "http://ip-api.com/json/$ip"
            val request = Request.Builder().url(url).build()
            val content = client.newCall(request).execute().body.string()
            val json = JSONObject(content)
            val country = json.getString("country")
            val city = json.getString("city")
            sb.append(String.format(Utils.application.getString(R.string.country_s), country))
                .append("\n")
                .append(String.format(Utils.application.getString(R.string.city_s), city))
                .append("\n")
                .append(String.format(Utils.application.getString(R.string.ip_s), ip)).append("\n")
        }
        val platform = ReflectionUtils.getObjectField(wamCall, "callPeerPlatform") as String?
        if (platform != null)
            sb.append(String.format(Utils.application.getString(R.string.platform_s), platform))
                .append("\n")
        val wppVersion = ReflectionUtils.getObjectField(wamCall, "callPeerAppVersion") as String?
        if (wppVersion != null)
            sb.append(
                String.format(
                    Utils.application.getString(R.string.wpp_version_s),
                    wppVersion
                )
            ).append("\n")

        Utils.showNotification(
            Utils.application.getString(R.string.call_information),
            sb.toString()
        )
    }

    private fun alwaysOnline() {
        if (!xprefs.getBoolean("always_online", false)) return
        val stateChange = Unobfuscator.loadStateChangeMethod(classLoader)
        stateChange.hook {
            replaceUnit { }
        }
    }

    private fun doubleTapReaction() {
        if (!xprefs.getBoolean("doubletap2like", false)) return

        val emoji = xprefs.getString("doubletap2like_emoji", "👍") ?: "👍"

        val conversationRowClass = Unobfuscator.loadConversationRowClass(classLoader)

        conversationRowClass!!.resolve().constructor { }.hookAll {
            after {
                val viewGroup = instance as ViewGroup
                viewGroup.setOnTouchListener(null)
            }
        }

        ConversationItemListener.conversationListeners.add(object :
            ConversationItemListener.OnConversationItemListener() {
            override fun onItemBind(
                fMessage: FMessageWpp,
                view: ViewGroup,
                position: Int,
                convertView: View?
            ) {
                val messageId = fMessage.key.messageID
                val onMultiClickListener = object : OnMultiClickListener(2, 500) {
                    override fun onMultiClick(v: View) {
                        if (!ConversationItemListener.isViewBoundToMessage(view, messageId)) return
                        val reactionView =
                            v.findViewById<ViewGroup>(Utils.getID("reactions_bubble_layout", "id"))
                        if (reactionView != null && reactionView.isVisible) {
                            for (i in 0 until reactionView.childCount) {
                                val child = reactionView.getChildAt(i)
                                if (child is TextView) {
                                    if (child.text.toString().contains(emoji)) {
                                        WppCore.sendReaction("", fMessage.getObject())
                                        return
                                    }
                                }
                            }
                        }
                        WppCore.sendReaction(emoji, fMessage.getObject())
                    }
                }
                view.setOnClickListener(onMultiClickListener)
            }
        })
    }

    private fun stampCopiedMessage() {
        if (!xprefs.getBoolean("stamp_copied_message", false)) return

        val copiedMessage = Unobfuscator.loadCopiedMessageMethod(classLoader)

        copiedMessage.hook {
            before {
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                val collection = args.last() as java.util.Collection<*>
                args[args.lastIndex] = object : ArrayList<Any>(collection as Collection<Any>) {
                    override val size: Int
                        get() = 1
                }
            }
        }
    }

    private fun animationList() {
        val animation = xprefs.getString("animation_list", "default") ?: "default"

        val onChangeStatus = Unobfuscator.loadOnChangeStatus(classLoader)
        logDebug(Unobfuscator.getMethodDescriptor(onChangeStatus))
        val field1 = Unobfuscator.loadViewHolderField1(classLoader)
        logDebug(Unobfuscator.getFieldDescriptor(field1))
        val absViewHolderClass = Unobfuscator.loadAbsViewHolder(classLoader)

        onChangeStatus.hook {
            after {
                val viewHolder = field1.get(instance)
                val viewField =
                    ReflectionUtils.findFieldUsingFilter(absViewHolderClass) { field -> field.type == View::class.java }
                val view = viewField.get(viewHolder) as View

                if (animation != "default") {
                    view.startAnimation(AnimationUtil.getAnimation(animation))
                } else if (properties.containsKey("home_list_animation")) {
                    val anim =
                        AnimationUtil.getAnimation(properties.getProperty("home_list_animation"))
                    if (anim != null) {
                        view.startAnimation(anim)
                    }
                }
            }
        }
    }

    private fun sendAudioType(selectedAudioType: Int) {
        val sendAudioTypeMethod = Unobfuscator.loadMediaTypeMethod(classLoader)

        var newFile: File? = null

        sendAudioTypeMethod.hook {
            before {
                newFile = null
                val results = ReflectionUtils.findInstancesOfType(args, Int::class.javaObjectType)
                if (results.size < 2) {
                    return@before
                }

                val mediaType = results[0]
                val sourceType = results[1]

                if (mediaType.second == 2) {
                    if (selectedAudioType > 0) {
                        val audioTypeValue = sourceType.second as Int
                        val targetAudioType = selectedAudioType - 1
                        args[sourceType.first] = targetAudioType

                        if (audioTypeValue != targetAudioType && targetAudioType == 1) {
                            Utils.showToast(
                                Utils.getString(R.string.converting_audio),
                                Toast.LENGTH_LONG
                            )
                            val fileMedia = args[2]
                            val fieldFile = ReflectionUtils.getFieldByExtendType(
                                fileMedia!!.javaClass,
                                File::class.java
                            ) ?: run {
                                logDebug("File field not found")
                                return@before
                            }
                            val file = fieldFile.get(fileMedia) as File
                            newFile = AudioOpusConverter.convert(file.absolutePath)
                            if (newFile != null) {
                                file.delete()
                                fieldFile.set(fileMedia, newFile)
                            }
                        }
                    }
                }
            }
        }

        val originFMessageField = Unobfuscator.loadOriginFMessageField(classLoader)
        val forwardAudioTypeMethod = Unobfuscator.loadForwardAudioTypeMethod(classLoader)

        forwardAudioTypeMethod.hook {
            after {
                val fMessage = result
                originFMessageField.isAccessible = true
                originFMessageField.setInt(fMessage, selectedAudioType - 1)
            }
        }
    }

    private fun autoNextStatus() {
        val statusPlaybackContactFragmentClass = Unobfuscator.findFirstClassUsingName(
            classLoader,
            StringMatchType.EndsWith,
            "StatusPlaybackContactFragment"
        )
        val runNextStatusMethod = Unobfuscator.loadNextStatusRunMethod(classLoader)

        runNextStatusMethod.hook {
            before {
                val obj = ReflectionUtils.getObjectField(instance, "A01")
                if (statusPlaybackContactFragmentClass.isInstance(obj)) {
                    result = null
                }
            }
        }

        val onPlayBackFinished = Unobfuscator.loadOnPlaybackFinished(classLoader)
        onPlayBackFinished.hook {
            replaceUnit { }
        }
    }


    private fun filterItems(filterItems: String) {
        val idsFilter: Set<Int> by lazy {
            filterItems.split("\n").map {
                Utils.getID(it.trim(), "id")
            }.filter {
                it > 0
            }.toSet()
        }
        ViewHookDispatcher.onAttachedToWindow(this) { view ->
            val id = view.id
            if (id > 0 && idsFilter.contains(id) && view.isVisible) {
                view.visibility = View.GONE
            }
        }

        val visibilityMask = 0x0000000C
        ViewHookDispatcher.onSetFlags(this) { view, flags, mask ->
            if ((mask and visibilityMask) == 0) return@onSetFlags flags
            val id = view.id
            if (id <= 0 || !idsFilter.contains(id)) return@onSetFlags flags
            (flags and visibilityMask.inv()) or View.GONE
        }
    }

    private fun showOnline(showOnline: Boolean) {
        val checkOnlineMethod = Unobfuscator.loadCheckOnlineMethod(classLoader)
        checkOnlineMethod.hook {
            before {
                val message = args[0] as Message
                if (message.arg1 != 5) return@before
                val baseBundle = message.obj as BaseBundle
                val jid = baseBundle.getString("jid")
                if (TextUtils.isEmpty(jid)) return@before
                val userjid = FMessageWpp.UserJid(jid)
                if (userjid.isGroup) return@before
                val waContact = WaContactWpp.getWaContactFromJid(userjid)
                val name = waContact?.displayName ?: "Unknown"
                if (showOnline)
                    Utils.showToast(
                        String.format(
                            Utils.application.getString(R.string.toast_online),
                            name
                        ), Toast.LENGTH_SHORT
                    )
                Tasker.sendTaskerEvent(name, WppCore.stripJID(jid), "contact_online")
            }
        }
    }

    private fun hookSearchbar(filterChats: String?) {
        if (filterChats.isNullOrEmpty()) return
        val searchbar = Unobfuscator.loadViewAddSearchBarMethod(classLoader)
        val searchBarID = Utils.getID("my_search_bar", "id")

        searchbar.hook {
            before {
                var view: View? = null
                if (args[0] is View) {
                    view = args[0] as View
                } else {
                    val auxFace = (method as Method).parameterTypes[0]
                    val method =
                        ReflectionUtils.findMethodUsingFilter(auxFace) { m -> m.returnType == View::class.java }
                    val currentActivity = WppCore.getCurrentActivity()
                    view = method.invoke(args[0], currentActivity) as View?
                }

                if (view != null && (view.id == searchBarID || view.findViewById<View>(searchBarID) != null) && filterChats != "2") {
                    result = null
                }
            }
        }

        try {
            if (filterChats != "2") {
                val loadMySearchBar = Unobfuscator.loadMySearchBarMethod(classLoader)
                loadMySearchBar.hook {
                    replaceUnit { }
                }
            }
        } catch (_: Exception) {
        }

        val addSeachBar = Unobfuscator.loadAddOptionSearchBarMethod(classLoader)
        val curPageField = Unobfuscator.loadGetCurrentPageInHomeField(classLoader)

        var homeActivity: Any? = null
        var originPageId = 0

        addSeachBar.hook {
            before {
                if (filterChats != "1") return@before
                homeActivity = instanceOrNull
                if (Modifier.isStatic(method.modifiers)) {
                    homeActivity = args[0]
                }
                originPageId = 0
                if (curPageField.type == Int::class.javaPrimitiveType) {
                    originPageId = curPageField.getInt(homeActivity)
                    curPageField.setInt(homeActivity, 1)
                }
            }
            after {
                if (originPageId != 0) {
                    curPageField.setInt(homeActivity, originPageId)
                }
            }
        }

        WppCore.homeActivityClass.resolve().firstMethod {
            name = "onPrepareOptionsMenu"
            superclass()
            parameters(Menu::class.java)
        }.hook {
            after {
                val menu = args[0] as Menu
                val item = menu.findItem(Utils.getID("menuitem_search", "id"))
                item?.isVisible = filterChats == "1"
            }
        }
    }

    override fun getPluginName(): String {
        return "Others"
    }
}
