package io.github.elwinmage.phonebackup

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** A scrolling column of simple widgets, rebuilt when its state changes. */
abstract class Screen : Activity() {
    protected lateinit var prefs: Prefs
    protected lateinit var content: LinearLayout

    protected abstract fun build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val margin = dp(20)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margin, margin, margin, margin)
        }
        val scroll = ScrollView(this).apply {
            addView(content)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(scroll)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        // Android stops asking after two refusals: open the settings of the app instead
        val refused = permissions.zip(results.toList()).filter { it.second != PackageManager.PERMISSION_GRANTED }
        if (refused.isNotEmpty() && refused.none { shouldShowRequestPermissionRationale(it.first) }) {
            openAppSettings()
        }
        build()
    }

    protected fun granted(vararg names: String) =
        names.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    protected fun openAppSettings() = open(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)

    protected fun open(action: String) = startActivity(Intent(action, Uri.parse("package:$packageName")))

    // --- widgets -------------------------------------------------------------

    protected fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    protected fun text(value: String, size: Float = 15f) = TextView(this).apply {
        text = value
        textSize = size
        setPadding(0, dp(if (size > 16) 14 else 6), 0, dp(6))
        content.addView(this)
    }

    protected fun field(label: Int, value: String, type: Int): EditText {
        text(getString(label))
        return EditText(this).apply {
            setText(value)
            contentDescription = getString(label)
            inputType = type or if (type == InputType.TYPE_CLASS_NUMBER) 0 else InputType.TYPE_CLASS_TEXT
            content.addView(this)
        }
    }

    protected fun action(label: String, onClick: (Button) -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick(this) }
        content.addView(this)
    }
}
