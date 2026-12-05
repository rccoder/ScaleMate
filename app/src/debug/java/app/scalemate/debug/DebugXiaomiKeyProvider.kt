package app.scalemate.debug

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import app.scalemate.xiaomi.XiaomiBleDevice
import app.scalemate.xiaomi.XiaomiFailure
import app.scalemate.xiaomi.XiaomiKeyProvider
import app.scalemate.xiaomi.XiaomiStepResult
import java.io.ByteArrayOutputStream

/**
 * Deterministic fake of the Xiaomi cloud login used for emulator UI checks.
 * It is loaded reflectively only when the app is launched with the mock flag,
 * and never ships in release builds.
 *
 * Any non-empty account/password reaches the captcha step. The captcha answer
 * is 1234, the email code is 123456, and the returned key is 000102…0f.
 */
class DebugXiaomiKeyProvider : XiaomiKeyProvider {
    private var stage = Stage.IDLE

    private enum class Stage { IDLE, CAPTCHA, EMAIL, READY }

    override suspend fun login(
        username: String,
        password: CharArray,
        region: String,
    ): XiaomiStepResult {
        password.fill('\u0000')
        delay()
        if (username.isBlank()) return XiaomiStepResult.Failure(XiaomiFailure.INVALID_CREDENTIALS)
        stage = Stage.CAPTCHA
        return XiaomiStepResult.Captcha(captchaImage())
    }

    override suspend fun submitCaptcha(code: String): XiaomiStepResult {
        delay()
        if (stage != Stage.CAPTCHA) return XiaomiStepResult.Failure(XiaomiFailure.CAPTCHA)
        if (code.trim() != "1234") {
            return XiaomiStepResult.Captcha(captchaImage())
        }
        stage = Stage.EMAIL
        return XiaomiStepResult.EmailCode("t***@example.com")
    }

    override suspend fun submitEmailCode(code: String): XiaomiStepResult {
        delay()
        if (stage != Stage.EMAIL) return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        if (code.trim() != "123456") {
            return XiaomiStepResult.Failure(XiaomiFailure.EMAIL_CODE)
        }
        stage = Stage.READY
        return XiaomiStepResult.Devices(DEVICES)
    }

    override suspend fun listDevices(): XiaomiStepResult {
        delay()
        if (stage != Stage.READY) return XiaomiStepResult.Failure(XiaomiFailure.INVALID_CREDENTIALS)
        return XiaomiStepResult.Devices(DEVICES)
    }

    override suspend fun fetchBeaconKey(device: XiaomiBleDevice): XiaomiStepResult {
        delay()
        if (stage != Stage.READY) return XiaomiStepResult.Failure(XiaomiFailure.API)
        return XiaomiStepResult.Key(ByteArray(16) { it.toByte() })
    }

    override fun reset() {
        stage = Stage.IDLE
    }

    private fun delay() {
        Thread.sleep(350)
    }

    private fun captchaImage(): ByteArray {
        val bitmap = createBitmap(320, 96)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(238, 238, 238))
        val paint = Paint().apply {
            color = Color.rgb(32, 32, 32)
            textSize = 54f
            isAntiAlias = true
        }
        canvas.drawText("1234", 96f, 68f, paint)
        paint.color = Color.rgb(120, 120, 120)
        paint.strokeWidth = 2f
        canvas.drawLine(10f, 26f, 300f, 70f, paint)
        canvas.drawLine(20f, 80f, 280f, 18f, paint)
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        return output.toByteArray()
    }

    private companion object {
        val DEVICES = listOf(
            XiaomiBleDevice(
                name = "小米体脂秤 S400",
                model = "MJTZC01YM",
                mac = "AA:BB:CC:DD:EE:FF",
                did = "blt.3.mock-s400",
                region = "cn",
            ),
            XiaomiBleDevice(
                name = "小米体重秤 2",
                model = "MJTZC02YM",
                mac = "11:22:33:44:55:66",
                did = "blt.3.mock-weight2",
                region = "cn",
            ),
        )
    }
}
