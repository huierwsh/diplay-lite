package com.shilapi.diplay.lite

import android.view.Surface
import com.shilapi.xcertplay.media.AndroidMediaSink

object LiteVideoBridge {
    private const val SCREEN_MAIN = 110
    private const val SCREEN_ALT = 111

    private val lock = Any()

    @Volatile private var sink: AndroidMediaSink? = null
    @Volatile private var surface: Surface? = null

    @Volatile private var videoSizeListener: ((Int, Int) -> Unit)? = null

    fun setVideoSizeListener(listener: ((Int, Int) -> Unit)?) {
        videoSizeListener = listener
    }

    fun notifyVideoSize(width: Int, height: Int) {
        videoSizeListener?.invoke(width, height)
    }

    fun bindSink(newSink: AndroidMediaSink?) = synchronized(lock) {
        sink = newSink
        newSink?.let { current -> surface?.let { applySurface(current, it) } }
    }

    fun updateSurface(newSurface: Surface?) = synchronized(lock) {
        val previous = surface
        surface = newSurface
        val current = sink ?: return@synchronized
        if (previous != null && previous !== newSurface) {
            current.clearSurface(SCREEN_MAIN, previous)
            current.clearSurface(SCREEN_ALT, previous)
        }
        if (newSurface != null) applySurface(current, newSurface)
    }

    private fun applySurface(target: AndroidMediaSink, value: Surface) {
        target.setSurface(SCREEN_MAIN, value)
        target.setSurface(SCREEN_ALT, value)
    }
}