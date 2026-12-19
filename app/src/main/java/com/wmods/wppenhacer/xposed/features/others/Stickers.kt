package com.wmods.wppenhacer.xposed.features.others

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.PixelCopy
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.ViewHookDispatcher
import com.wmods.wppenhacer.xposed.core.components.AlertDialogWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.setTouchClickAndLongClickListener
import java.lang.reflect.Modifier

class Stickers(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    override fun doHook() {

        if (xprefs.getBoolean("alertsticker", false)) {
            val stickerContainerId = Utils.getID("stickerContainer", "id")
            ViewHookDispatcher.onAttachedToWindow(this) { view ->
                if (view.id != stickerContainerId) return@onAttachedToWindow
                if (view.tag == "wae_hooked") return@onAttachedToWindow
                view.tag = "wae_hooked"
                view.setTouchClickAndLongClickListener(
                    onClick = {
                        showAlertDialog(view)
                    },
                    onLongClick = {
                        view.performLongClick()
                    }
                )
            }
        }
        if (xprefs.getBoolean("remove_sticker_white_outline", false)) {
            hookRemoveOutline()
        }
    }

    private fun hookRemoveOutline() {
        hookOutlineStep("colored outline") {
            Unobfuscator.loadStickerColoredOutline(classLoader).hook {
                before {
                    val source = args[0] as Bitmap
                    val safeConfig = source.config ?: Bitmap.Config.ARGB_8888
                    result = source.copy(safeConfig, true)
                }
            }
        }

        hookOutlineStep("sticker style") {
            Unobfuscator.loadStickerStyleConstructor(classLoader).hook {
                before {
                    args[STYLE_ARG_OUTLINE_ENABLED] = false
                }
            }
        }

        hookOutlineStep("video frame") {
            Unobfuscator.loadStickerVideoFrameMethod(classLoader).hook {
                before {
                    args[FRAME_ARG_DRAW_OUTLINE] = false
                }
            }
        }
    }

    private fun hookOutlineStep(name: String, hook: () -> Unit) {
        try {
            hook()
        } catch (e: Throwable) {
            logDebug("Sticker outline may stay visible, failed to hook $name", e)
        }
    }

    private fun isBitmapNonBlank(bmp: Bitmap): Boolean {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return false
        val safeBmp = if (bmp.config == Bitmap.Config.HARDWARE) {
            runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return true
        } else {
            bmp
        }
        return try {
            val stepX = (safeBmp.width / 8).coerceAtLeast(1)
            val stepY = (safeBmp.height / 8).coerceAtLeast(1)
            var y = stepY / 2
            while (y < safeBmp.height) {
                var x = stepX / 2
                while (x < safeBmp.width) {
                    if (Color.alpha(safeBmp.getPixel(x, y)) > 8) {
                        return true
                    }
                    x += stepX
                }
                y += stepY
            }
            false
        } finally {
            if (safeBmp !== bmp) safeBmp.recycle()
        }
    }

    private fun extractBitmapFromObject(obj: Any?, depth: Int = 0): Bitmap? {
        if (obj == null || depth > 2) return null
        if (obj is Bitmap) {
            if (!obj.isRecycled && obj.width > 0 && obj.height > 0) {
                val copy = runCatching { obj.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                if (copy != null && isBitmapNonBlank(copy)) return copy
                copy?.recycle()
            }
            return null
        }
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val ft = field.type
                if (ft.isPrimitive || ft == String::class.java) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                if (value is Bitmap) {
                    val found = extractBitmapFromObject(value, depth + 1)
                    if (found != null) return found
                } else if (depth < 2 && (value is Drawable || value.javaClass.name.startsWith("com.whatsapp") || value.javaClass.name.startsWith("X."))) {
                    val found = extractBitmapFromObject(value, depth + 1)
                    if (found != null) return found
                }
            }
            cls = cls.superclass
        }
        return null
    }

    private fun drawViewToBitmap(target: View): Bitmap? {
        if (target.width <= 0 || target.height <= 0) return null
        return runCatching {
            val bmp = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            target.draw(canvas)
            if (isBitmapNonBlank(bmp)) bmp else {
                bmp.recycle()
                null
            }
        }.getOrNull()
    }

    private fun findActivity(context: Context): Activity? {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return ctx as? Activity
    }

    private fun captureViaPixelCopy(context: Context, target: View, onCaptured: (Bitmap) -> Unit): Boolean {
        val activity = findActivity(context) ?: return false
        val window = activity.window ?: return false
        if (target.width <= 0 || target.height <= 0 || !target.isAttachedToWindow) return false
        return runCatching {
            val loc = IntArray(2)
            target.getLocationInWindow(loc)
            val rect = Rect(loc[0], loc[1], loc[0] + target.width, loc[1] + target.height)
            if (rect.width() <= 0 || rect.height() <= 0) return false
            val bmp = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
            PixelCopy.request(
                window,
                rect,
                bmp,
                { result ->
                    if (result == PixelCopy.SUCCESS && isBitmapNonBlank(bmp)) {
                        onCaptured(bmp)
                    } else {
                        bmp.recycle()
                    }
                },
                Handler(Looper.getMainLooper())
            )
            true
        }.getOrDefault(false)
    }

    private fun showAlertDialog(view: View) {
        val context = view.context
        val stickerView = view.findViewById<ImageView?>(
            Utils.getID("sticker", "id")
        ) ?: return

        val dialog = AlertDialogWpp(context)
        dialog.setTitle(context.getString(R.string.send_sticker))
        val linearLayout = LinearLayout(context)
        linearLayout.orientation = LinearLayout.VERTICAL
        linearLayout.gravity = Gravity.CENTER_HORIZONTAL
        val padding = Utils.dipToPixels(16)
        linearLayout.setPadding(padding, padding, padding, padding)
        val image = ImageView(context)
        val size = Utils.dipToPixels(96)
        val params = LinearLayout.LayoutParams(size, size)
        params.bottomMargin = padding
        image.layoutParams = params
        image.scaleType = ImageView.ScaleType.FIT_CENTER

        val srcDrawable = stickerView.drawable
        if (srcDrawable is BitmapDrawable && srcDrawable.bitmap != null && !srcDrawable.bitmap.isRecycled) {
            image.setImageBitmap(srcDrawable.bitmap)
        } else {
            // Animated WebP / video / sound / Lottie stickers use GPU-accelerated or bound drawables
            // that draw blank on a software Canvas or second ImageView.
            // 1. Try extracting the active frame Bitmap directly or drawing a non-blank snapshot:
            val instantBitmap = extractBitmapFromObject(srcDrawable)
                ?: drawViewToBitmap(stickerView)
                ?: drawViewToBitmap(view)
            if (instantBitmap != null) {
                image.setImageBitmap(instantBitmap)
            } else {
                val cloned = runCatching { srcDrawable?.constantState?.newDrawable(context.resources)?.mutate() }.getOrNull()
                if (cloned != null && cloned !is Animatable) {
                    image.setImageDrawable(cloned)
                }
            }
            // 2. Also capture the exact GPU-rendered pixels from the sticker tray BEFORE dialog.show()
            // covers or dims the screen — guaranteed to show animated & sound stickers!
            if (instantBitmap == null) {
                captureViaPixelCopy(context, view) { gpuBitmap ->
                    image.setImageBitmap(gpuBitmap)
                }
            }
        }
        linearLayout.addView(image)

        val text = TextView(context)
        text.text = context.getString(R.string.do_you_want_to_send_sticker)
        text.textAlignment = View.TEXT_ALIGNMENT_CENTER
        linearLayout.addView(text)

        dialog.setView(linearLayout)
        dialog.setPositiveButton(
            context.getString(R.string.send)
        ) { _, _ -> view.performClick() }
        dialog.setNegativeButton(
            context.getString(R.string.cancel),
            null
        )
        dialog.show()
    }


    override fun getPluginName(): String {
        return "Stickers"
    }

    private companion object {
        const val STYLE_ARG_OUTLINE_ENABLED = 2
        const val FRAME_ARG_DRAW_OUTLINE = 6
    }
}
