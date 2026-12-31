package ai.skydive.agent.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import ai.skydive.agent.MainActivity
import ai.skydive.agent.VoiceLaunch
import ai.skydive.agent.accessibility.SkydiveAccessibilityService
import ai.skydive.agent.capabilities.ImageToolsHub
import ai.skydive.agent.core.AgentPrefs
import ai.skydive.agent.vision.ScreenShareSessionHub
import ai.skydive.agent.voice.VoiceAssistantEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (ai.skydive.agent.core.JarvisPolicy.asleep(context)) return
        val app = context.applicationContext
        when (intent.action) {
            "ai.skydive.agent.MUTE" -> {
                if (!McpState.isInLiveCall.value) return
                VoiceAssistantEngine.getShared(app).second.toggleCallMute()
            }
            "ai.skydive.agent.END" -> {
                if (!McpState.isInLiveCall.value) return
                VoiceAssistantEngine.getShared(app).second.endLiveCall()
            }
            "ai.skydive.agent.START" -> {
                val hasMic = ContextCompat.checkSelfPermission(
                    app, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMic && AgentPrefs.isAiConsentAccepted(app)) {
                    VoiceAssistantEngine.getShared(app).second.startLiveCall()
                } else {
                    val launch = Intent(app, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        VoiceLaunch.authorize(this)
                    }
                    runCatching { app.startActivity(launch) }
                }
            }
            "ai.skydive.agent.OCR" -> {
                if (SkydiveAccessibilityService.instance == null && !ScreenShareSessionHub.isActive()) {
                    Toast.makeText(
                        app,
                        "Enable Direct Screen Share or Screen Control first",
                        Toast.LENGTH_SHORT
                    ).show()
                    return
                }
                val pending = goAsync()
                McpState.setCaption("Scanning screen text…")
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val res = runCatching {
                            ImageToolsHub.extractScreenText(app, script = "auto")
                        }.getOrNull()
                        withContext(Dispatchers.Main) {
                            if (res != null && res.ok && res.text.isNotBlank()) {
                                val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("Tomodachi OCR", res.text))
                                val preview = res.text.replace('\n', ' ').take(80)
                                McpState.setCaption("Copied ${res.text.length} chars: \"$preview\"")
                                Toast.makeText(app, "Copied screen text (${res.text.length} chars)", Toast.LENGTH_SHORT).show()
                            } else {
                                McpState.setCaption("No readable text found on screen")
                                Toast.makeText(app, "No readable text found on screen", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
