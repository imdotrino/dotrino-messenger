package com.dotrino.messenger

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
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

    /** An image full screen, inside the app. */
    fun showImage(a: Activity, file: File) {
        val bmp = thumb(file, 2048) ?: return a.toast(t("conv.openFailed"))
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val box = FrameLayout(a).apply {
            setBackgroundColor(Color.BLACK)
            addView(ImageView(a).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER; tag = "image-view" },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(a.label("✕", 26f, Color.WHITE).apply {
                contentDescription = t("conv.back"); tag = "player-close"
                setPadding(a.px(18), a.px(18), a.px(18), a.px(18))
                setOnClickListener { d.dismiss() }
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        }
        d.setContentView(box)
        d.show()
    }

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
