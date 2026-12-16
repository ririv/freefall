package run.freefall.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.*
import android.view.ViewGroup

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 24)
        }
        fun label(s: String) { panel.addView(TextView(this).apply { text = s; textSize = 16f }) }
        fun field(h: String, secret: Boolean = false): EditText = EditText(this).apply {
            hint = h
            inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
            if (secret) { isSaveEnabled = false; importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO }
            panel.addView(this)
        }
        label("Freefall · Android")
        label("Choose direct model API (no server) or your existing Freefall Brain.")
        val direct = CheckBox(this).apply { text = "Direct OpenAI-compatible API"; isChecked = true }
        panel.addView(direct)
        val apiBase = field("Model Base URL (https://.../v1)").apply { setSingleLine(); setText(getPreferences(0).getString("apiBase","")) }
        val apiKey = field("Model API key",true).apply { setSingleLine() }
        val model = field("Vision model ID").apply { setSingleLine(); setText(getPreferences(0).getString("model","")) }
        val stt = field("Transcription model ID").apply { setSingleLine(); setText(getPreferences(0).getString("stt","whisper-1")) }
        val speak = CheckBox(this).apply { text = "Speak replies using Android TTS"; isChecked = true }
        panel.addView(speak)
        val endpoint = field("wss://brain.example.com/v1/session").apply { setSingleLine(); setText(getPreferences(0).getString("endpoint", "")) }
        val token = field("Brain session token (required for remote)", true).apply { setSingleLine() }
        val targets = field("Allowed apps: com.android.chrome, ...").apply {
            setText(getPreferences(0).getString("apps", "")); minLines = 2
        }
        val task = field("What should Freefall do? (optional with voice)").apply { minLines = 2 }
        val drive = CheckBox(this).apply { text = "Automatically execute ordinary actions"; isChecked = true }
        panel.addView(drive)
        val voice = CheckBox(this).apply { text = "Enable hold-to-talk microphone" }
        panel.addView(voice)
        val live = CheckBox(this).apply { text = "Live multimodal mode (requires voice and configured Live model)" }
        panel.addView(live)
        fun updateMode() {
            val enabled = direct.isChecked
            listOf(apiBase,apiKey,model,stt,speak).forEach { it.visibility = if (enabled) android.view.View.VISIBLE else android.view.View.GONE }
            listOf(endpoint,token,live).forEach { it.visibility = if (enabled) android.view.View.GONE else android.view.View.VISIBLE }
            if (enabled) live.isChecked = false
        }
        direct.setOnCheckedChangeListener { _, _ -> updateMode() }
        updateMode()
        live.setOnCheckedChangeListener { _, checked -> if (checked) voice.isChecked = true }
        voice.setOnCheckedChangeListener { _, checked -> if (!checked) live.isChecked = false }
        fun button(name: String, action: () -> Unit) {
            panel.addView(Button(this).apply { text = name; setOnClickListener { action() } })
        }
        button("Enable accessibility service") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("Start session") {
            val service = FreefallService.instance
            val pkgs = targets.text.toString().split(Regex("[,;\\s]+")).filter { it.isNotBlank() }.distinct()
            val request = task.text.toString().trim()
            val url = endpoint.text.toString().trim()
            val secret = token.text.toString().trim()
            val config = if (direct.isChecked) DirectConfig(apiBase.text.toString().trim(),
                apiKey.text.toString().trim(),model.text.toString().trim(),stt.text.toString().trim(),speak.isChecked) else null
            val error = if (config != null) config.validation() ?: if (voice.isChecked && config.sttModel.isBlank()) "Enter a transcription model" else null
                else Endpoint.validate(url, secret)
            if (error != null) { Toast.makeText(this,error,Toast.LENGTH_LONG).show(); return@button }
            if (service == null || pkgs.isEmpty() || pkgs.size > 20 || pkgs.any {
                    !it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) || it == packageName ||
                    packageManager.getLaunchIntentForPackage(it) == null
                } || (!voice.isChecked && request.isBlank()) || (live.isChecked && request.isNotBlank())) {
                Toast.makeText(this,"Enable service; enter installed launchable app packages. Live uses voice, not an initial text task.",Toast.LENGTH_LONG).show()
                return@button
            }
            if (voice.isChecked && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 10)
                Toast.makeText(this,"Grant microphone permission, then Start again.",Toast.LENGTH_LONG).show()
                return@button
            }
            val host = java.net.URI(config?.base ?: url).host
            AlertDialog.Builder(this).setTitle("Start Freefall session?")
                .setMessage("Screen and selected app elements will be sent to $host (and its configured model provider in remote Brain mode). Apps: ${pkgs.joinToString()}. " +
                    (if (voice.isChecked) "Audio is sent while holding Talk. " else "") +
                    (if (drive.isChecked) "Ordinary actions run automatically; the Brain can ask for risky actions. " else "Dry run: no device input. ") +
                    "Stop is always visible. Avoid sensitive screens.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Start") { _, _ ->
                    getPreferences(0).edit().putString("endpoint",url).putString("apps",pkgs.joinToString(", ")).apply()
                    // Token is never persisted. Keep it only in the WebSocket request.
                    token.text.clear(); apiKey.text.clear()
                    if (config != null) getPreferences(0).edit().putString("apiBase",config.base)
                        .putString("model",config.model).putString("stt",config.sttModel).apply()
                    service.startSession(pkgs, request, drive.isChecked, url, secret, voice.isChecked, live.isChecked, config)
                    if (voice.isChecked) {
                        try { startForegroundService(Intent(this, MicService::class.java)) }
                        catch (_: Exception) { service.stopSession(); Toast.makeText(this,"Cannot start microphone service",Toast.LENGTH_LONG).show(); return@setPositiveButton }
                    }
                    // Keep the Activity visible until Android grants while-in-use microphone service access.
                    val deadline = android.os.SystemClock.elapsedRealtime() + 4000
                    fun launchWhenReady() {
                        if (voice.isChecked && !MicService.ready) {
                            if (android.os.SystemClock.elapsedRealtime() < deadline) {
                                android.os.Handler(mainLooper).postDelayed({ launchWhenReady() },100)
                            } else {
                                service.stopSession()
                                Toast.makeText(this,"Microphone service did not start",Toast.LENGTH_LONG).show()
                            }
                            return
                        }
                        val launch = packageManager.getLaunchIntentForPackage(pkgs.first())
                        if (launch != null) startActivity(launch) else moveTaskToBack(true)
                    }
                    launchWhenReady()
                }.show()
        }
        button("Stop sharing") { FreefallService.instance?.stopSession() }
        setContentView(ScrollView(this).apply { addView(panel, ViewGroup.LayoutParams(-1, -2)) })
    }
}

