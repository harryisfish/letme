package com.letme.remote

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.util.DisplayMetrics
import android.view.KeyEvent
import android.view.WindowManager
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class CommandExecutor(private val ctx: Context) {

    var mediaProjection: MediaProjection? = null

    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun execute(cmd: String, params: JSONObject): JSONObject = when (cmd) {
        "volume_set"     -> setVolume(params.optInt("value", 50))
        "volume_up"      -> adjustVolume(AudioManager.ADJUST_RAISE)
        "volume_down"    -> adjustVolume(AudioManager.ADJUST_LOWER)
        "volume_mute"    -> toggleMute()
        "brightness_set" -> setBrightness(params.optInt("value", 50))
        "brightness_up"  -> adjustBrightness(25)
        "brightness_down"-> adjustBrightness(-25)
        "screen_off"     -> screenOff()
        "screenshot"     -> takeScreenshot()
        "media_pause"    -> mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE, "media_pause")
        "media_play"     -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY, "media_play")
        "status"         -> getStatus()
        else             -> err("Unknown command: $cmd")
    }

    // ── Volume ──────────────────────────────────────────────────────────

    private fun setVolume(percent: Int): JSONObject {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, percent.coerceIn(0, 100) * max / 100, 0)
        return ack("volume_set")
    }

    private fun adjustVolume(dir: Int): JSONObject {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
        val name = if (dir == AudioManager.ADJUST_RAISE) "volume_up" else "volume_down"
        return ack(name)
    }

    private fun toggleMute(): JSONObject {
        val muted = audio.isStreamMute(AudioManager.STREAM_MUSIC)
        audio.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (muted) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE, 0
        )
        return ack("volume_mute")
    }

    // ── Brightness ──────────────────────────────────────────────────────

    private fun setBrightness(percent: Int): JSONObject {
        if (!Settings.System.canWrite(ctx)) return err("Write Settings not granted")
        Settings.System.putInt(ctx.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(ctx.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS,
            percent.coerceIn(0, 100) * 255 / 100)
        return ack("brightness_set")
    }

    private fun adjustBrightness(delta: Int): JSONObject {
        if (!Settings.System.canWrite(ctx)) return err("Write Settings not granted")
        val cur = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        val next = (cur + delta * 255 / 100).coerceIn(0, 255)
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, next)
        return ack(if (delta > 0) "brightness_up" else "brightness_down")
    }

    // ── Screen Off ──────────────────────────────────────────────────────

    private fun screenOff(): JSONObject {
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val cn = ComponentName(ctx, LetMeDeviceAdminReceiver::class.java)
        if (!dpm.isAdminActive(cn)) return err("Device Admin not enabled")
        dpm.lockNow()
        return ack("screen_off")
    }

    // ── Screenshot ──────────────────────────────────────────────────────

    private fun takeScreenshot(): JSONObject {
        val projection = mediaProjection
            ?: return err("Screenshot not granted. Please open app and grant permission.")

        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val dpi = metrics.densityDpi

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        var vd: VirtualDisplay? = null

        try {
            vd = projection.createVirtualDisplay(
                "letme-screenshot", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, null
            )

            Thread.sleep(400)

            val image = reader.acquireLatestImage() ?: return err("Capture failed")
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val rowPadding = rowStride - pixelStride * w

            val bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buffer)
            image.close()

            val cropped = if (rowPadding > 0) Bitmap.createBitmap(bmp, 0, 0, w, h) else bmp
            if (cropped !== bmp) bmp.recycle()

            val baos = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, 50, baos)
            cropped.recycle()

            return JSONObject().apply {
                put("type", "screenshot")
                put("data", Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
            }
        } finally {
            vd?.release()
            reader.close()
        }
    }

    // ── Media Control ───────────────────────────────────────────────────

    private fun mediaKey(keyCode: Int, name: String): JSONObject {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return ack(name)
    }

    // ── Status ──────────────────────────────────────────────────────────

    private fun getStatus(): JSONObject {
        val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val curVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val brightness = try {
            Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS) * 100 / 255
        } catch (_: Exception) { -1 }
        val battery = (ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val screenOn = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

        return JSONObject().apply {
            put("type", "status")
            put("data", JSONObject().apply {
                put("volume", if (maxVol > 0) curVol * 100 / maxVol else 0)
                put("brightness", brightness)
                put("battery", battery)
                put("screen_on", screenOn)
                put("model", Build.MODEL)
            })
        }
    }

    // ── Helpers ─────────────────────────────────────────────────────────

    private fun ack(cmd: String) = JSONObject().apply {
        put("type", "ack")
        put("cmd", cmd)
        put("success", true)
    }

    private fun err(msg: String) = JSONObject().apply {
        put("type", "error")
        put("message", msg)
    }
}
