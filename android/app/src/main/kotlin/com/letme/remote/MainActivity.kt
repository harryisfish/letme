package com.letme.remote

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var statusText: TextView
    private lateinit var serverInput: EditText
    private lateinit var tokenInput: EditText

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            RemoteService.mediaProjectionResultCode = result.resultCode
            RemoteService.mediaProjectionData = result.data
            toast("Screenshot permission granted")
        }
        refreshStatus()
    }

    private val deviceAdminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ -> refreshStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("letme", Context.MODE_PRIVATE)
        serverInput = findViewById(R.id.server_input)
        tokenInput = findViewById(R.id.token_input)
        statusText = findViewById(R.id.status_text)

        serverInput.setText(prefs.getString("server_url", ""))
        tokenInput.setText(prefs.getString("token", ""))

        findViewById<Button>(R.id.btn_start).setOnClickListener { startRemoteService() }
        findViewById<Button>(R.id.btn_stop).setOnClickListener { stopRemoteService() }
        findViewById<Button>(R.id.btn_screenshot_perm).setOnClickListener { requestScreenCapture() }
        findViewById<Button>(R.id.btn_device_admin).setOnClickListener { requestDeviceAdmin() }
        findViewById<Button>(R.id.btn_write_settings).setOnClickListener { requestWriteSettings() }

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun startRemoteService() {
        val server = serverInput.text.toString().trim()
        val token = tokenInput.text.toString().trim()
        if (server.isEmpty() || token.isEmpty()) {
            toast("Please enter server URL and token")
            return
        }

        prefs.edit {
            putString("server_url", server)
            putString("token", token)
        }

        val intent = Intent(this, RemoteService::class.java).apply {
            putExtra("server_url", server)
            putExtra("token", token)
        }
        startForegroundService(intent)
        toast("Service started")
        refreshStatus()
    }

    private fun stopRemoteService() {
        stopService(Intent(this, RemoteService::class.java))
        toast("Service stopped")
        refreshStatus()
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun requestDeviceAdmin() {
        val cn = ComponentName(this, LetMeDeviceAdminReceiver::class.java)
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, cn)
            putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Used to lock screen remotely")
        }
        deviceAdminLauncher.launch(intent)
    }

    private fun requestWriteSettings() {
        if (Settings.System.canWrite(this)) {
            toast("Already granted")
        } else {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        }
    }

    private fun refreshStatus() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val cn = ComponentName(this, LetMeDeviceAdminReceiver::class.java)

        val sb = StringBuilder()
        sb.appendLine("Service:        ${if (RemoteService.isRunning) "Running" else "Stopped"}")
        sb.appendLine("Screenshot:     ${if (RemoteService.mediaProjectionData != null) "Ready" else "Not granted"}")
        sb.appendLine("Device Admin:   ${if (dpm.isAdminActive(cn)) "Active" else "Inactive"}")
        sb.append("Write Settings: ${if (Settings.System.canWrite(this)) "Granted" else "Not granted"}")
        statusText.text = sb.toString()
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
