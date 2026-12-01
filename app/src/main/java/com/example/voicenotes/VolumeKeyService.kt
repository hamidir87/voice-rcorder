package com.example.voicenotes

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

class VolumeKeyService : AccessibilityService() {

    companion object {
        @Volatile var connected = false
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Logger.init(this)
        connected = true
        Logger.log("A11Y", "connected")
        RecorderService.onChange?.invoke()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        Logger.log("A11Y", "disconnected")
        RecorderService.onChange?.invoke()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        if (k != KeyEvent.KEYCODE_VOLUME_UP && k != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val interactive = getSystemService(PowerManager::class.java).isInteractive
        val down = event.action == KeyEvent.ACTION_DOWN
        // وقتی صفحه روشن است ولوم عادی کار کند
        if (interactive) {
            if (down && event.repeatCount == 0) Logger.log("A11Y", "volume key with screen ON -> passed to system")
            return false
        }
        val off = RecorderService.screenOffAt
        val offFor = when {
            off <= 0 -> "?"
            RecorderService.screenOnAt > off -> "~0s (just turned off)"
            else -> "${(SystemClock.elapsedRealtime() - off) / 1000}s"
        }
        val locked = getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
        Logger.log("A11Y", "key ${if (down) "DOWN" else "UP"} code=$k repeat=${event.repeatCount} screenOffFor=$offFor locked=$locked")
        if (down && event.repeatCount == 0) {
            if (!RecorderService.hotKey("accessibility")) {
                Logger.log("A11Y", "assistant service not active -> key ignored")
                return false
            }
        } else if (!RecorderService.running) {
            return false
        }
        return true // کلید مصرف شود تا ولوم تغییر نکند
    }
}
