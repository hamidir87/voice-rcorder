package com.example.voicenotes

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.PowerManager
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
        // وقتی صفحه روشن است ولوم عادی کار کند
        if (getSystemService(PowerManager::class.java).isInteractive) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            Logger.log("A11Y", "volume key seen with screen off, keyCode=$k")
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
