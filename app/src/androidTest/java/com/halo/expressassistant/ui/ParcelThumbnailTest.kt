package com.halo.expressassistant.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.color.MaterialColors
import com.halo.expressassistant.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ParcelThumbnailTest {
    @Test fun usesMatchingIconShapesAndFitsWideImages() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.Theme_ExpressAssistant)
            val size = context.resources.getDimensionPixelSize(R.dimen.parcel_thumbnail_size)
            val inset = context.resources.getDimensionPixelSize(R.dimen.parcel_thumbnail_inset)
            val fill = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSecondaryContainer, Color.BLACK)
            val thumbnail = ParcelThumbnail(context)
            for (sourceHeight in listOf(96, 48)) {
                thumbnail.setImageBitmap(Bitmap.createBitmap(96, sourceHeight, Bitmap.Config.ARGB_8888).apply {
                    density = Bitmap.DENSITY_NONE
                    eraseColor(Color.RED)
                })
                val spec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
                thumbnail.measure(spec, spec)
                thumbnail.layout(0, 0, size, size)
                val pixels = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                thumbnail.draw(Canvas(pixels))

                val imageHeight = (size - 2 * inset) * sourceHeight / 96
                val imageTop = (size - imageHeight) / 2
                assertEquals(inset, thumbnail.paddingLeft)
                assertEquals(Color.TRANSPARENT, pixels.getPixel(1, 1))
                assertEquals(fill, pixels.getPixel(inset + 1, imageTop + 1))
                assertEquals(fill, pixels.getPixel(size / 2, imageTop - 2))
                assertEquals(Color.RED, pixels.getPixel(size / 2, imageTop + 2))
                assertEquals(Color.RED, pixels.getPixel(size / 2, size / 2))
            }
        }
    }
}
