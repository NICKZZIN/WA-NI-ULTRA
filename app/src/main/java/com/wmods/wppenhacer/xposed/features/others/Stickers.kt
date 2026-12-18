package com.wmods.wppenhacer.xposed.features.others

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.Gravity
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

    private fun captureStickerPreviewBitmap(stickerView: ImageView, drawable: Drawable?, targetPx: Int): Bitmap? {
        return runCatching {
            val w = stickerView.width.takeIf { it > 0 }
                ?: drawable?.intrinsicWidth?.takeIf { it > 0 }
                ?: targetPx
            val h = stickerView.height.takeIf { it > 0 }
                ?: drawable?.intrinsicHeight?.takeIf { it > 0 }
                ?: targetPx
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            if (stickerView.width > 0 && stickerView.height > 0) {
                stickerView.draw(canvas)
            } else if (drawable != null) {
                val oldBounds = drawable.copyBounds()
                drawable.setBounds(0, 0, w, h)
                drawable.draw(canvas)
                if (!oldBounds.isEmpty) drawable.bounds = oldBounds
            }
            bmp
        }.getOrNull()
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
            // Animated WebP / sound / Lottie drawables in WhatsApp bind their Callback to stickerView
            // and render blank if attached directly to a second ImageView. Clone when supported, or
            // render a guaranteed visible snapshot from stickerView!
            val cloned = runCatching { srcDrawable?.constantState?.newDrawable(context.resources)?.mutate() }.getOrNull()
            if (cloned != null && cloned !is Animatable) {
                image.setImageDrawable(cloned)
            } else {
                val snapshot = captureStickerPreviewBitmap(stickerView, srcDrawable, size)
                if (snapshot != null) {
                    image.setImageBitmap(snapshot)
                } else if (cloned != null) {
                    image.setImageDrawable(cloned)
                    runCatching { (cloned as? Animatable)?.start() }
                } else if (srcDrawable != null) {
                    image.setImageDrawable(srcDrawable)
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
