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
    private var projectionResult: ((Intent?) -> Unit)? = null
    @Deprecated("Activity result for platform capture consent")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode == 21) {
            val callback = projectionResult; projectionResult = null
            callback?.invoke(if (resultCode == RESULT_OK) data else null)
        }
    }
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
        label("Decision model (optional)")
        val deciderMode = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,
                listOf("Local rules","Decisions API","Compatible JSON API"))
            setSelection(getPreferences(0).getInt("deciderMode",0).coerceIn(0,2))
        }
        panel.addView(deciderMode)
        val deciderBase = field("Decider Base URL (blank = same as planner)").apply { setSingleLine(); setText(getPreferences(0).getString("deciderBase","")) }
        val deciderKey = field("Decider API key (blank = reuse only same endpoint)",true).apply { setSingleLine() }
        val deciderModel = field("Decider model ID").apply { setSingleLine(); setText(getPreferences(0).getString("deciderModel","gpt-6-luna")) }
        val stt = field("Transcription model ID").apply { setSingleLine(); setText(getPreferences(0).getString("stt","whisper-1")) }
        val stream = CheckBox(this).apply { text = "Stream planner responses"; isChecked = getPreferences(0).getBoolean("stream",true) }
        panel.addView(stream)
        val realtime = field("Realtime model ID (optional, e.g. gpt-realtime)").apply {
            setSingleLine(); setText(getPreferences(0).getString("realtime",""))
        }
        val mcpUrl = field("MCP Streamable HTTP URL (optional)").apply { setSingleLine(); setText(getPreferences(0).getString("mcpUrl","")) }
        val mcpKey = field("MCP API key (optional, separate)",true).apply { setSingleLine() }
        val mcpTools = field("Allowed MCP tool names, comma separated").apply { setText(getPreferences(0).getString("mcpTools","")) }
        val speak = CheckBox(this).apply { text = "Speak replies (Realtime if configured, otherwise Android TTS)"; isChecked = true }
        panel.addView(speak)
        val endpoint = field("wss://brain.example.com/v1/session").apply { setSingleLine(); setText(getPreferences(0).getString("endpoint", "")) }
        val token = field("Brain session token (required for remote)", true).apply { setSingleLine() }
        val targets = field("Allowed apps: com.android.chrome, ...").apply {
            setText(getPreferences(0).getString("apps", "")); minLines = 2
        }
        val task = field("What should Freefall do? (optional with voice)").apply { minLines = 2 }
        val drive = CheckBox(this).apply { text = "Automatically execute ordinary actions"; isChecked = true }
        panel.addView(drive)
        val projection = CheckBox(this).apply { text = "High-rate screen capture (Android screen-sharing consent)"; isChecked = false }
        panel.addView(projection)
        val voice = CheckBox(this).apply { text = "Enable hold-to-talk microphone" }
        panel.addView(voice)
        val live = CheckBox(this).apply { text = "Live multimodal mode (requires voice and configured Live model)" }
        panel.addView(live)
        fun updateMode() {
            val enabled = direct.isChecked
            listOf(apiBase,apiKey,model,stt,speak,deciderMode,stream,realtime,mcpUrl,mcpKey,mcpTools).forEach { it.visibility = if (enabled) android.view.View.VISIBLE else android.view.View.GONE }
            listOf(endpoint,token,live).forEach { it.visibility = if (enabled) android.view.View.GONE else android.view.View.VISIBLE }
            listOf(deciderBase,deciderKey,deciderModel).forEach {
                it.visibility = if (enabled && deciderMode.selectedItemPosition > 0) android.view.View.VISIBLE else android.view.View.GONE
            }
            if (enabled) live.isChecked = false
        }
        deciderMode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) = updateMode()
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = updateMode()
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
            val mainBase = apiBase.text.toString().trim().trimEnd('/')
            val mainKey = apiKey.text.toString().trim()
            val db = deciderBase.text.toString().trim().trimEnd('/').ifBlank { mainBase }
            val dk = deciderKey.text.toString().trim().ifBlank { if (db == mainBase) mainKey else "" }
            val dc = if (direct.isChecked && deciderMode.selectedItemPosition > 0)
                DeciderConfig(if (deciderMode.selectedItemPosition == 1) "decisions" else "structured",
                    db,dk,deciderModel.text.toString().trim()) else null
            val mc = if (direct.isChecked && mcpUrl.text.toString().isNotBlank())
                McpConfig(mcpUrl.text.toString().trim(),mcpKey.text.toString().trim(),
                    mcpTools.text.toString().split(Regex("[,;\\s]+")).filter { it.isNotBlank() }.toSet()) else null
            val config = if (direct.isChecked) DirectConfig(mainBase,
                mainKey,model.text.toString().trim(),stt.text.toString().trim(),speak.isChecked,dc,mc,stream.isChecked,realtime.text.toString().trim()) else null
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
                    (if (dc != null) "The decision model at ${java.net.URI(dc.base).host} also receives screen/context and spoken transcripts. " else "") +
                    (if (voice.isChecked) "Audio is sent while holding Talk. " else "") +
                    (if (config?.realtimeModel?.isNotBlank() == true) "Realtime uses the model endpoint for streamed voice. " else "") +
                    (if (mc != null) "MCP tools at ${java.net.URI(mc.url).host}: ${mc.allowed.joinToString()}. Tool arguments and results can reach the planner. External calls require approval. " else "") +
                    (if (drive.isChecked) "Ordinary actions run automatically; the Brain can ask for risky actions. " else "Dry run: no device input. ") +
                    "Full-display capture may include notifications and system overlays. Stop is always visible. Avoid sensitive screens.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Start") { _, _ ->
                    getPreferences(0).edit().putString("endpoint",url).putString("apps",pkgs.joinToString(", ")).apply()
                    // Token is never persisted. Keep it only in the WebSocket request.
                    token.text.clear(); apiKey.text.clear(); deciderKey.text.clear(); mcpKey.text.clear()
                    if (config != null) getPreferences(0).edit().putString("apiBase",config.base)
                        .putString("model",config.model).putString("stt",config.sttModel)
                        .putInt("deciderMode",deciderMode.selectedItemPosition).putString("deciderBase",deciderBase.text.toString().trim())
                        .putString("deciderModel",deciderModel.text.toString().trim())
                        .putBoolean("stream",stream.isChecked).putString("realtime",config.realtimeModel)
                        .putString("mcpUrl",mcpUrl.text.toString().trim()).putString("mcpTools",mcpTools.text.toString()).apply()
                    val useProjection = projection.isChecked
                    val useVoice = voice.isChecked
                    val useLive = live.isChecked
                    val auto = drive.isChecked
                    fun launchSession(consent: Intent?) {
                    if (useProjection && consent == null) {
                        Toast.makeText(this,"Screen sharing not authorized",Toast.LENGTH_LONG).show(); return
                    }
                    service.startSession(pkgs, request, auto, url, secret, useVoice, useLive, config, useProjection)
                    if (consent != null) {
                        try { startForegroundService(Intent(this,ProjectionService::class.java).putExtra("consent",consent)) }
                        catch (_: Exception) { service.stopSession(); Toast.makeText(this,"Cannot start screen capture",Toast.LENGTH_LONG).show(); return }
                    }
                    if (useVoice) {
                        try { startForegroundService(Intent(this, MicService::class.java)) }
                        catch (_: Exception) { service.stopSession(); Toast.makeText(this,"Cannot start microphone service",Toast.LENGTH_LONG).show(); return }
                    }
                    // Keep the Activity visible until Android grants while-in-use microphone service access.
                    val deadline = android.os.SystemClock.elapsedRealtime() + 4000
                    fun launchWhenReady() {
                        if ((useVoice && !MicService.ready) || (useProjection && !ProjectionService.ready)) {
                            if (android.os.SystemClock.elapsedRealtime() < deadline) {
                                android.os.Handler(mainLooper).postDelayed({ launchWhenReady() },100)
                            } else {
                                service.stopSession()
                                Toast.makeText(this,"Capture service did not start",Toast.LENGTH_LONG).show()
                            }
                            return
                        }
                        val launch = packageManager.getLaunchIntentForPackage(pkgs.first())
                        if (launch != null) startActivity(launch) else moveTaskToBack(true)
                    }
                    launchWhenReady()
                    }
                    if (useProjection) {
                        service.stopSession()
                        projectionResult = { launchSession(it) }
                        val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)
                        val capture = if (android.os.Build.VERSION.SDK_INT >= 34)
                            manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
                            else manager.createScreenCaptureIntent()
                        startActivityForResult(capture,21)
                    } else launchSession(null)
                }.show()
        }
        button("Stop sharing") { FreefallService.instance?.stopSession() }
        setContentView(ScrollView(this).apply { addView(panel, ViewGroup.LayoutParams(-1, -2)) })
    }
}

