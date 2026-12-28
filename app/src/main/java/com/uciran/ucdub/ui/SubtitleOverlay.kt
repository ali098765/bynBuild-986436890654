package com.uciran.ucdub.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.uciran.ucdub.overlay.AppSettings
import com.uciran.ucdub.overlay.CaptionOverlayView

/** Connects the floating caption window to the capture service. */
class SubtitleOverlay(private val context: Context, private val targetLanguage: String) {
    private val main = Handler(Looper.getMainLooper())
    private var view: CaptionOverlayView? = null

    fun show() {
        main.post {
            if (view != null || !Settings.canDrawOverlays(context)) return@post
            context.getSharedPreferences("overlay", Context.MODE_PRIVATE)
                .edit().putString("lang", targetLanguage).apply()
            view = CaptionOverlayView(context, AppSettings(context), object : CaptionOverlayView.Callbacks {
                // These buttons are hidden in the window's layout.
                override fun onToggleClicked() {}
                override fun onClearClicked() {}
                override fun onSettingsClicked() {}
                override fun onCloseClicked() {}
                override fun onToggleDirectionClicked() {}
                override fun onCaptionModeClicked() {}
                override fun onClickThroughChanged(enabled: Boolean) {}
                override fun onExportClicked() {}
            }).also {
                it.attach()
                it.setRunningState(true)
            }
        }
    }

    /** Adds the next streamed piece of the original or the translation. */
    fun append(source: Boolean, text: String) {
        main.post { if (source) view?.setInput(text) else view?.setOutput(text) }
    }

    fun clear() {
        main.post { view?.clear() }
    }

    fun onScreenChanged() {
        main.post { view?.onScreenChanged() }
    }

    fun hide() {
        main.post {
            view?.detach()
            view = null
        }
    }
}
