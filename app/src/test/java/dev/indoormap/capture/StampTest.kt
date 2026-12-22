package dev.indoormap.capture

import android.graphics.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StampTest {
    @Test fun stampStaysInsideCropAtEveryRotationAndMirror() {
        val bitmap = Bitmap.createBitmap(680, 400, Bitmap.Config.ARGB_8888)
        val crop = Rect(20, 20, 660, 380)
        for (angle in listOf(0, 90, 180, 270)) for (mirror in listOf(false, true)) {
            bitmap.eraseColor(Color.WHITE)
            Stamp.draw(Canvas(bitmap), crop, angle, mirror, "2026-12-22  08:12:25", "9.8 m/s²   ·   1010 hPa")
            assertEquals(Color.WHITE, bitmap.getPixel(340, 200))
            assertEquals(Color.WHITE, bitmap.getPixel(5, 5))
            val left = (angle == 0 || angle == 270) xor (mirror && angle % 180 == 0)
            val bottom = (angle == 0 || angle == 90) xor (mirror && angle % 180 != 0)
            assertNotEquals(Color.WHITE, bitmap.getPixel(if (left) 38 else 642, if (bottom) 362 else 38))
        }
    }
}
