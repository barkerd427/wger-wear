package io.github.barkerd427.wgerwear.screenshots

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/**
 * Screenshot output for docs/screenshots (scripts/screenshots.sh pulls the directory). Every image is
 * cut to the round screen: transparent outside the circle, as on the watch. Synthetic data only.
 */
object Shots {
    val dir: File
        get() = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "screenshots")
            .apply { mkdirs() }

    fun round(src: Bitmap): Bitmap {
        val soft = if (src.config == Bitmap.Config.HARDWARE) src.copy(Bitmap.Config.ARGB_8888, false) else src
        val out = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawCircle(soft.width / 2f, soft.height / 2f, minOf(soft.width, soft.height) / 2f, p)
        p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        c.drawBitmap(soft, 0f, 0f, p)
        return out
    }

    fun save(name: String, bitmap: Bitmap) {
        File(dir, "$name.png").outputStream().use { round(bitmap).compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
