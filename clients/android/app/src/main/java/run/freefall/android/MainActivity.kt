package run.freefall.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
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
        label("Freefall · Android preview")
        label("Connect via USB: adb reverse tcp:8765 tcp:8765. Brain must listen on the computer's loopback.")
        val target = EditText(this).apply { hint = "Target app package (e.g. com.android.chrome)"; setSingleLine() }
        panel.addView(target)
        val task = EditText(this).apply { hint = "What should Freefall do?"; minLines = 2 }
        panel.addView(task)
        val drive = CheckBox(this).apply { text = "Allow approved touch actions (otherwise dry-run)" }
        panel.addView(drive)
        fun button(name: String, action: () -> Unit) {
            panel.addView(Button(this).apply { text = name; setOnClickListener { action() } })
        }
        button("Enable accessibility service") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("Start task") {
            val service = FreefallService.instance
            val pkg = target.text.toString().trim()
            val request = task.text.toString().trim()
            if (service == null || !pkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) ||
                pkg == packageName || request.isBlank()) {
                Toast.makeText(this, "Enable service; enter a different app package and task.", Toast.LENGTH_LONG).show()
                return@button
            }
            AlertDialog.Builder(this).setTitle("Share screen with local Brain?")
                .setMessage("Only while the selected app is foreground. Screenshots can include notifications or system overlays; the Brain may send them to your configured model provider. Password fields are excluded from the element table. Do not use with sensitive screens. Stop is always available.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Start") { _, _ ->
                    service.startSession(pkg, request, drive.isChecked)
                    // User opens target manually, no package visibility permissions needed.
                    moveTaskToBack(true)
                }.show()
        }
        button("Stop sharing") { FreefallService.instance?.stopSession() }
        setContentView(ScrollView(this).apply { addView(panel, ViewGroup.LayoutParams(-1, -2)) })
    }
}
