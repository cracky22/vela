package de.cracky.vela.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

private fun Context.activity(): Activity? {
    var c = this
    while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}

/**
 * Solange dieses Composable in der Komposition ist, gilt für das GANZE Activity-Fenster FLAG_SECURE
 * (Screenshot, Bildschirmaufnahme, Cast und Vorschau in „Zuletzt verwendet“ sind gesperrt) – zusätzlich zu
 * securePolicy des Dialogs. Ab Android 14 wird außerdem [onCaptureDetected] aufgerufen, wenn trotzdem
 * ein Screenshot erkannt wird (z. B. Hersteller-Funktionen); der Aufrufer schließt dann die Ansicht.
 */
@Composable
fun SecureWindow(onCaptureDetected: () -> Unit = {}) {
    val act = LocalContext.current.activity() ?: return
    DisposableEffect(act) {
        act.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) act.setRecentsScreenshotEnabled(false)
        var cb: Activity.ScreenCaptureCallback? = null
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                cb = Activity.ScreenCaptureCallback { onCaptureDetected() }
                act.registerScreenCaptureCallback(act.mainExecutor, cb)
            } catch (_: SecurityException) { cb = null }
        }
        onDispose {
            act.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 33) act.setRecentsScreenshotEnabled(true)
            if (Build.VERSION.SDK_INT >= 34) cb?.let { try { act.unregisterScreenCaptureCallback(it) } catch (_: Exception) {} }
        }
    }
}
