package com.dotrino.messenger

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.provider.MediaStore
import android.widget.LinearLayout
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.MediaController
import androidx.core.content.FileProvider
import android.widget.VideoView
import java.io.File

/**
 * Plays an audio or video that arrived in a chat (an own device's preview, dueño 2026-12-04), with
 * the system's own player view: nothing of what the file carries runs, and if the phone cannot
 * open the format the view says so. The file is the app's own (its media folder): another app
 * only gets a document when the person taps it and picks that app ([openWith]).
 */
object Player {
    fun show(a: Activity, file: File, video: Boolean) {
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val view = VideoView(a).apply { tag = "player" }
        val controls = MediaController(a).apply { setAnchorView(view) }
        view.setMediaController(controls)
        view.setVideoURI(Uri.fromFile(file))
        view.setOnPreparedListener { view.start(); controls.show(0) }
        view.setOnErrorListener { _, _, _ -> a.toast(t("conv.playFailed")); d.dismiss(); true }
        val box = FrameLayout(a).apply {
            setBackgroundColor(Color.BLACK)
            // Audio has no picture: the controls in the middle are all there is.
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, if (video) ViewGroup.LayoutParams.MATCH_PARENT else a.px(1), Gravity.CENTER))
            addView(a.label("✕", 26f, Color.WHITE).apply {
                contentDescription = t("conv.back"); tag = "player-close"
                setPadding(a.px(18), a.px(18), a.px(18), a.px(18))
                setOnClickListener { d.dismiss() }
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
            setOnClickListener { controls.show(0) }
        }
        d.setContentView(box)
        d.setOnDismissListener { view.stopPlayback() }
        d.show()
    }

    /** An image that arrived, small enough for a bubble: decoded at most [max] px on its long side, or null if it does not decode. */
    fun thumb(file: File, max: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** An image full screen, inside the app: zoom (pinch, double tap), drag, and its actions on top. */
    fun showImage(a: Activity, file: File, name: String, mime: String) {
        val bmp = thumb(file, 4096) ?: return a.toast(t("conv.openFailed"))
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val box = FrameLayout(a).apply {
            setBackgroundColor(Color.BLACK)
            addView(ZoomImageView(a).apply { setImageBitmap(bmp); tag = "image-view"; contentDescription = name },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(LinearLayout(a).apply {
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(0x88000000.toInt())
                addView(a.label(name, 14f, Color.WHITE).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(a.px(16), 0, a.px(8), 0) },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(barButton(a, "⇪", t("conv.share"), "viewer-share") { share(a, file, name, mime) })
                addView(barButton(a, "⬇", t("conv.download"), "viewer-download") { save(a, file, name, mime) })
                addView(barButton(a, "✕", t("conv.close"), "player-close") { d.dismiss() })
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        }
        d.setContentView(box)
        d.show()
    }

    private fun barButton(a: Activity, sym: String, desc: String, id: String, run: () -> Unit) = a.label(sym, 22f, Color.WHITE).apply {
        contentDescription = desc; tag = id
        setPadding(a.px(14), a.px(16), a.px(14), a.px(16))
        setOnClickListener { run() }
    }

    /**
     * Hands the file to another app (the system's share sheet), under its own name: a copy in the
     * cache's `share/` folder, the only other place the FileProvider hands out. The copy is
     * replaced by the next one shared.
     */
    fun share(a: Activity, file: File, name: String, mime: String) {
        val dir = File(a.cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val copy = File(dir, safe(name))
        try { file.copyTo(copy, overwrite = true) } catch (e: Exception) { return a.toast(t("conv.shareFailed")) }
        val uri = FileProvider.getUriForFile(a, "${a.packageName}.media", copy)
        val send = Intent(Intent.ACTION_SEND).setType(mime.ifEmpty { "application/octet-stream" })
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { a.startActivity(Intent.createChooser(send, t("conv.share"))) }
        catch (e: ActivityNotFoundException) { a.toast(t("conv.shareFailed")) }
    }

    /** Saves a copy in the phone's Downloads folder (MediaStore: no permission needed), and says so. */
    fun save(a: Activity, file: File, name: String, mime: String) {
        Thread {
            val ok = try {
                val v = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safe(name))
                    put(MediaStore.Downloads.MIME_TYPE, mime.ifEmpty { "application/octet-stream" })
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val r = a.contentResolver
                val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw IllegalStateException("no row in Downloads")
                r.openOutputStream(uri).use { out -> file.inputStream().use { it.copyTo(out ?: throw IllegalStateException("no stream")) } }
                r.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                true
            } catch (e: Exception) { android.util.Log.w("messenger", "could not save a file to Downloads", e); false }
            a.runOnUiThread { a.toast(t(if (ok) "conv.saved" else "conv.saveFailed")) }
        }.start()
    }

    /** A name that can be a file name: no folders, no control characters. */
    private fun safe(name: String) = name.substringAfterLast('/').replace(Regex("[\\u0000-\\u001f\\u007f]"), "").trim().ifEmpty { "archivo" }.take(120)

    /**
     * A document (or any file the app does not show) opened with another app of the phone, the one
     * the person picks: read-only, this one file, granted for this tap (FileProvider). No app for
     * it: said.
     */
    fun openWith(a: Activity, file: File, mime: String) {
        val uri = FileProvider.getUriForFile(a, "${a.packageName}.media", file)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime.ifEmpty { "application/octet-stream" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { a.startActivity(Intent.createChooser(view, t("conv.open"))) }
        catch (e: ActivityNotFoundException) { a.toast(t("conv.openFailed")) }
    }
}
