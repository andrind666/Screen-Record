package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast

class PermissionActivity : Activity() {

    companion object {
        private const val REQ_MEDIA_PROJECTION = 101
        private const val REQ_RUNTIME_PERMISSIONS = 102
    }

    private var requestLaunched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) {
            requestLaunched = savedInstanceState.getBoolean("request_launched", false)
        }
        if (requestLaunched) return

        // Jika sudah merekam, langsung hentikan saja
        if (ScreenRecordService.isRecording) {
            ScreenRecordService.requestStop(this)
            finish()
            return
        }

        val missing = collectRequiredPermissions()
        if (missing.isNotEmpty()) {
            requestLaunched = true
            requestPermissions(missing.toTypedArray(), REQ_RUNTIME_PERMISSIONS)
        } else {
            launchMediaProjectionPrompt()
        }
    }

    private fun collectRequiredPermissions(): List<String> {
        val list = mutableListOf<String>()
        val audioSource = ScreenRecordService.getSavedAudioSource(this)

        if (audioSource != ScreenRecordService.AUDIO_NONE &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.RECORD_AUDIO)
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RUNTIME_PERMISSIONS) {
            // Android 9 wajib punya izin penyimpanan
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(this, R.string.toast_storage_permission_required, Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            launchMediaProjectionPrompt()
        }
    }

    private fun launchMediaProjectionPrompt() {
        requestLaunched = true
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                val serviceIntent = Intent(this, ScreenRecordService::class.java).apply {
                    action = ScreenRecordService.ACTION_START
                    putExtra(ScreenRecordService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenRecordService.EXTRA_RESULT_DATA, data)
                }
                startForegroundService(serviceIntent)
            } else {
                Toast.makeText(this, R.string.toast_permission_denied, Toast.LENGTH_SHORT).show()
            }
        }
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("request_launched", requestLaunched)
    }
}
