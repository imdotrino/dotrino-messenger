package com.dotrino.messenger

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.VideoView
import java.io.File

/**
 * Plays an audio or video that arrived in a chat (an own device's preview, dueño 2026-12-04), with
 * the system's own player view: nothing of what the file carries runs, and if the phone cannot
 * open the format the view says so. The file is the app's own (its media folder): no other app
 * gets it.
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
}
