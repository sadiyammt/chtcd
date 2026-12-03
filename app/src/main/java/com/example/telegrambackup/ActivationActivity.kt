package com.example.telegrambackup

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class ActivationActivity : AppCompatActivity() {

    private lateinit var codeInput: EditText
    private lateinit var statusText: TextView
    private lateinit var activateButton: Button
    private lateinit var checkButton: Button
    private lateinit var renewalButton: Button
    private var wasAlreadyActivated = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wasAlreadyActivated = LicenseManager.isActivated(this)
        buildScreen()
        updateMode()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
            gravity = android.view.Gravity.CENTER_VERTICAL
        }

        val title = TextView(this).apply {
            text = "Syncora Activation"
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(title)

        val description = TextView(this).apply {
            text = "Enter your license code to activate this device. An internet connection is required for activation and every upload session."
            textSize = 14f
            setPadding(0, dp(10), 0, dp(20))
        }
        root.addView(description)

        codeInput = EditText(this).apply {
            hint = "Activation code"
            singleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        root.addView(codeInput, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(54)
        ))

        statusText = TextView(this).apply {
            text = ""
            textSize = 13f
            setPadding(0, dp(12), 0, dp(12))
        }
        root.addView(statusText)

        activateButton = Button(this).apply { text = "Activate License" }
        root.addView(activateButton)

        checkButton = Button(this).apply { text = "Check License" }
        root.addView(checkButton)

        renewalButton = Button(this).apply { text = "Request Renewal" }
        root.addView(renewalButton)

        setContentView(root)

        activateButton.setOnClickListener {
            setBusy(true, "Activating license…")
            LicenseManager.activate(this, codeInput.text?.toString().orEmpty()) { ok, message ->
                setBusy(false, message)
                if (ok) {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    startActivity(Intent(this, LockActivity::class.java))
                    finish()
                }
            }
        }

        checkButton.setOnClickListener {
            setBusy(true, "Checking license with server…")
            LicenseManager.checkLicense(this) { ok, message ->
                setBusy(false, message)
                if (ok) wasAlreadyActivated = true
                updateMode()
            }
        }

        renewalButton.setOnClickListener {
            setBusy(true, "Submitting renewal request…")
            LicenseManager.requestRenewal(this) { ok, message ->
                setBusy(false, message)
                if (ok) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateMode() {
        activateButton.visibility = if (wasAlreadyActivated) View.GONE else View.VISIBLE
        codeInput.visibility = if (wasAlreadyActivated) View.GONE else View.VISIBLE
        checkButton.visibility = if (wasAlreadyActivated) View.VISIBLE else View.GONE
        renewalButton.visibility = if (wasAlreadyActivated) View.VISIBLE else View.GONE
        if (wasAlreadyActivated && statusText.text.isNullOrBlank()) {
            statusText.text = "This device has a saved license. Connect to the internet to verify it."
        }
    }

    private fun setBusy(busy: Boolean, message: String) {
        statusText.text = message
        activateButton.isEnabled = !busy
        checkButton.isEnabled = !busy
        renewalButton.isEnabled = !busy
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
