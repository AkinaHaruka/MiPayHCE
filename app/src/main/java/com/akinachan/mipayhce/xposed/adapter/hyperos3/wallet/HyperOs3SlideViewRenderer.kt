package com.akinachan.mipayhce.xposed.adapter.hyperos3.wallet

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import com.akinachan.mipayhce.xposed.common.ReflectUtils

internal class HyperOs3SlideViewRenderer {

    fun renderSlideView(view: View, cardName: String, rawBitmap: Bitmap) {
        val ctx = view.context
        val res = ctx.resources
        val pkg = ctx.packageName

        fun findByName(name: String): View? {
            val id = res.getIdentifier(name, "id", pkg)
            return if (id != 0) view.findViewById(id) else null
        }

        view.background = RoundedBitmapDrawableFactory.create(res, rawBitmap).apply {
            cornerRadius = res.displayMetrics.density * 14f
            setAntiAlias(true)
        }
        view.foreground = null

        findByName("card_title_group")?.visibility = View.VISIBLE
        val titleView = (findByName("card_title") as? TextView)
            ?: (ReflectUtils.getField(view, "m") as? TextView)
            ?: (ReflectUtils.getField(view, "f14840m") as? TextView)
            ?: (ReflectUtils.getField(view, "f14998m") as? TextView)
        titleView?.apply {
            text = cardName
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 2f, Color.argb(140, 0, 0, 0))
            visibility = View.VISIBLE
        }

        val numView = (findByName("card_num") as? TextView)
            ?: (ReflectUtils.getField(view, "o") as? TextView)
            ?: (ReflectUtils.getField(view, "f14842o") as? TextView)
            ?: (ReflectUtils.getField(view, "f15000o") as? TextView)
        numView?.visibility = View.GONE
        (findByName("card_num_right") as? TextView)?.visibility = View.GONE
        (findByName("card_model_name") as? TextView)?.visibility = View.GONE
        (findByName("card_logo") as? ImageView)?.visibility = View.GONE
    }

    fun createSettingsIconDrawable(context: Context, rawBitmap: Bitmap): Drawable {
        val res = context.resources
        val pkg = context.packageName
        val wId = res.getIdentifier("set_swiping_card_bg_width", "dimen", pkg)
        val hId = res.getIdentifier("set_swiping_card_bg_height", "dimen", pkg)
        val density = res.displayMetrics.density
        val targetW = if (wId != 0) res.getDimensionPixelSize(wId) else (density * 52f).toInt()
        val targetH = if (hId != 0) res.getDimensionPixelSize(hId) else (density * 33f).toInt()
        val scaled = if (targetW > 0 && targetH > 0) {
            Bitmap.createScaledBitmap(rawBitmap, targetW, targetH, true)
        } else {
            rawBitmap
        }
        return RoundedBitmapDrawableFactory.create(res, scaled).apply {
            cornerRadius = density * 4f
            setAntiAlias(true)
        }
    }

    fun createNotificationIcon(context: Context, rawBitmap: Bitmap): Icon {
        val density = context.resources.displayMetrics.density
        val targetW = (density * 64f).toInt().coerceAtLeast(1)
        val targetH = (density * 40f).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(rawBitmap, targetW, targetH, true)
        val rounded = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(rounded)
        val radius = density * 6f
        val path = Path().apply {
            addRoundRect(RectF(0f, 0f, targetW.toFloat(), targetH.toFloat()), radius, radius, Path.Direction.CW)
        }
        canvas.clipPath(path)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(scaled, 0f, 0f, paint)
        return Icon.createWithBitmap(rounded)
    }
}
