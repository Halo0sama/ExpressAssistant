package com.halo.expressassistant.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView
import coil.load
import com.google.android.material.color.MaterialColors
import com.halo.expressassistant.R

class ParcelThumbnail @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {
    private val tileShape = Path()
    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSecondaryContainer, Color.TRANSPARENT)
    }
    private val imageBounds = RectF()
    private val imageClip = Path()

    init {
        val inset = resources.getDimensionPixelSize(R.dimen.parcel_thumbnail_inset)
        setPadding(inset, inset, inset, inset)
        scaleType = ScaleType.FIT_CENTER
    }

    fun bind(url: String) {
        val imageUrl = url.takeIf(String::isNotBlank)
        load(imageUrl) {
            crossfade(true)
            placeholder(R.drawable.ic_package)
            error(R.drawable.ic_package)
            fallback(R.drawable.ic_package)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        tileShape.setIconShape(0f, 0f, w.toFloat(), h.toFloat())
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawPath(tileShape, tilePaint)
        val image = drawable ?: return super.onDraw(canvas)
        // The fitted image may end before the edges of the padded background.
        imageBounds.set(image.bounds)
        imageMatrix.mapRect(imageBounds)
        imageBounds.offset(paddingLeft.toFloat(), paddingTop.toFloat())
        if (imageBounds.isEmpty) return super.onDraw(canvas)
        imageClip.setIconShape(imageBounds.left, imageBounds.top, imageBounds.right, imageBounds.bottom)
        val saved = canvas.save()
        canvas.clipPath(imageClip)
        super.onDraw(canvas)
        canvas.restoreToCount(saved)
    }

    /** The same superellipse approximation fits both the tile and the displayed image. */
    private fun Path.setIconShape(left: Float, top: Float, right: Float, bottom: Float) {
        val centerX = (left + right) / 2f
        val centerY = (top + bottom) / 2f
        val tangentX = (right - left) * 0.45f
        val tangentY = (bottom - top) * 0.45f
        rewind()
        moveTo(centerX, top)
        cubicTo(centerX + tangentX, top, right, centerY - tangentY, right, centerY)
        cubicTo(right, centerY + tangentY, centerX + tangentX, bottom, centerX, bottom)
        cubicTo(centerX - tangentX, bottom, left, centerY + tangentY, left, centerY)
        cubicTo(left, centerY - tangentY, centerX - tangentX, top, centerX, top)
        close()
    }
}
