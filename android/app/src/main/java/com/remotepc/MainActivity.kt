package com.remotepc

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Setup screen: relay URL, pairing key and stream quality, persisted locally. */
class MainActivity : AppCompatActivity() {

    companion object {
        const val PREFS = "remotepc"
        const val K_SERVER = "server"
        const val K_KEY = "key"
        const val K_QUALITY = "quality"
        const val K_WIDTH = "width"

        // (label, jpeg quality, max fps)
        val QUALITIES = listOf(
            Triple("Low - slow network", 35, 12),
            Triple("Balanced", 55, 18),
            Triple("High", 72, 20),
            Triple("Best - fast Wi-Fi", 85, 24)
        )
        val WIDTHS = listOf(
            "854 px (fastest)" to 854,
            "1280 px (default)" to 1280,
            "1600 px" to 1600,
            "1920 px (sharpest)" to 1920
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val serverField = findViewById<EditText>(R.id.serverUrl)
        val keyField = findViewById<EditText>(R.id.pairingKey)
        val qualitySpinner = findViewById<Spinner>(R.id.qualitySpinner)
        val resSpinner = findViewById<Spinner>(R.id.resSpinner)
        val status = findViewById<TextView>(R.id.statusText)

        serverField.setText(prefs.getString(K_SERVER, ""))
        keyField.setText(prefs.getString(K_KEY, ""))

        qualitySpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, QUALITIES.map { it.first })
        resSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, WIDTHS.map { it.first })

        qualitySpinner.setSelection(
            QUALITIES.indexOfFirst { it.second == prefs.getInt(K_QUALITY, 55) }.coerceAtLeast(0))
        resSpinner.setSelection(
            WIDTHS.indexOfFirst { it.second == prefs.getInt(K_WIDTH, 1280) }.coerceAtLeast(0))

        findViewById<Button>(R.id.connectBtn).setOnClickListener {
            val server = serverField.text.toString().trim()
            val key = keyField.text.toString().trim()
            if (server.isEmpty() || key.isEmpty()) {
                status.text = getString(R.string.err_fields)
                return@setOnClickListener
            }
            // Validate the key here rather than letting the connection fail
            // later with a confusing "wrong key" after a 40-second cold start.
            try {
                Proto.keyFromString(key)
            } catch (e: Exception) {
                status.text = e.message ?: "Invalid pairing key"
                return@setOnClickListener
            }

            val q = QUALITIES[qualitySpinner.selectedItemPosition]
            val w = WIDTHS[resSpinner.selectedItemPosition].second
            prefs.edit()
                .putString(K_SERVER, server)
                .putString(K_KEY, key)
                .putInt(K_QUALITY, q.second)
                .putInt(K_WIDTH, w)
                .apply()

            status.text = ""
            startActivity(Intent(this, RemoteActivity::class.java).apply {
                putExtra("server", server)
                putExtra("key", key)
                putExtra("quality", q.second)
                putExtra("fps", q.third)
                putExtra("width", w)
            })
        }
    }
}
