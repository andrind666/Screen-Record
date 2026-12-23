package com.example

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class SettingsActivity : Activity() {

    companion object {
        private const val REQ_PERMISSIONS = 201
    }

    private lateinit var tvStatusPill: TextView
    private lateinit var btnRecordToggle: Button
    private lateinit var btnAddTile: Button

    private lateinit var rowRes720p: LinearLayout
    private lateinit var rowRes1080p: LinearLayout
    private lateinit var rbRes720p: RadioButton
    private lateinit var rbRes1080p: RadioButton

    private lateinit var rowAudioNone: LinearLayout
    private lateinit var rowAudioMic: LinearLayout
    private lateinit var rowAudioInternal: LinearLayout
    private lateinit var rbAudioNone: RadioButton
    private lateinit var rbAudioMic: RadioButton
    private lateinit var rbAudioInternal: RadioButton
    private lateinit var tvAudioInternalTitle: TextView
    private lateinit var tvAudioInternalDesc: TextView

    private lateinit var tvPermMicStatus: TextView
    private lateinit var rowPermNotif: LinearLayout
    private lateinit var tvPermNotifStatus: TextView
    private lateinit var rowPermStorage: LinearLayout
    private lateinit var tvPermStorageStatus: TextView
    private lateinit var btnRequestPermissions: Button
    private lateinit var tvAllPermissionsOk: TextView

    private val stateListener: (Boolean) -> Unit = { recording ->
        runOnUiThread { updateRecordingStatus(recording) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        applyEdgeToEdgeInsets()
        bindViews()
        setupListeners()
        loadPreferences()
        refreshPermissionUi()
        updateRecordingStatus(ScreenRecordService.isRecording)
    }

    override fun onStart() {
        super.onStart()
        ScreenRecordService.onStateChanged = stateListener
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionUi()
        updateRecordingStatus(ScreenRecordService.isRecording)
    }

    override fun onStop() {
        if (ScreenRecordService.onStateChanged === stateListener) {
            ScreenRecordService.onStateChanged = null
        }
        super.onStop()
    }

    private fun applyEdgeToEdgeInsets() {
        val root = findViewById<ScrollView>(R.id.root_scroll)
        val container = findViewById<LinearLayout>(R.id.content_container)
        val basePaddingH = (16 * resources.displayMetrics.density).toInt()
        val basePaddingTop = (16 * resources.displayMetrics.density).toInt()
        val basePaddingBottom = (28 * resources.displayMetrics.density).toInt()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout()
                )
                container.setPadding(
                    basePaddingH + bars.left,
                    basePaddingTop + bars.top,
                    basePaddingH + bars.right,
                    basePaddingBottom + bars.bottom
                )
                insets
            }
        } else {
            @Suppress("DEPRECATION")
            root.setOnApplyWindowInsetsListener { _, insets ->
                container.setPadding(
                    basePaddingH + insets.systemWindowInsetLeft,
                    basePaddingTop + insets.systemWindowInsetTop,
                    basePaddingH + insets.systemWindowInsetRight,
                    basePaddingBottom + insets.systemWindowInsetBottom
                )
                insets
            }
        }
    }

    private fun bindViews() {
        tvStatusPill = findViewById(R.id.tv_status_pill)
        btnRecordToggle = findViewById(R.id.btn_record_toggle)
        btnAddTile = findViewById(R.id.btn_add_tile)

        rowRes720p = findViewById(R.id.row_res_720p)
        rowRes1080p = findViewById(R.id.row_res_1080p)
        rbRes720p = findViewById(R.id.rb_res_720p)
        rbRes1080p = findViewById(R.id.rb_res_1080p)

        rowAudioNone = findViewById(R.id.row_audio_none)
        rowAudioMic = findViewById(R.id.row_audio_mic)
        rowAudioInternal = findViewById(R.id.row_audio_internal)
        rbAudioNone = findViewById(R.id.rb_audio_none)
        rbAudioMic = findViewById(R.id.rb_audio_mic)
        rbAudioInternal = findViewById(R.id.rb_audio_internal)
        tvAudioInternalTitle = findViewById(R.id.tv_audio_internal_title)
        tvAudioInternalDesc = findViewById(R.id.tv_audio_internal_desc)

        tvPermMicStatus = findViewById(R.id.tv_perm_mic_status)
        rowPermNotif = findViewById(R.id.row_perm_notif)
        tvPermNotifStatus = findViewById(R.id.tv_perm_notif_status)
        rowPermStorage = findViewById(R.id.row_perm_storage)
        tvPermStorageStatus = findViewById(R.id.tv_perm_storage_status)
        btnRequestPermissions = findViewById(R.id.btn_request_permissions)
        tvAllPermissionsOk = findViewById(R.id.tv_all_permissions_ok)
    }

    private fun setupListeners() {
        btnRecordToggle.setOnClickListener {
            if (ScreenRecordService.isRecording) {
                ScreenRecordService.requestStop(this)
            } else {
                startActivity(Intent(this, PermissionActivity::class.java))
            }
        }

        btnAddTile.setOnClickListener {
            requestAddQuickSettingsTile()
        }

        rowRes720p.setOnClickListener { saveResolution(ScreenRecordService.RES_720P) }
        rowRes1080p.setOnClickListener { saveResolution(ScreenRecordService.RES_1080P) }

        rowAudioNone.setOnClickListener { saveAudioSource(ScreenRecordService.AUDIO_NONE) }
        rowAudioMic.setOnClickListener { saveAudioSource(ScreenRecordService.AUDIO_MIC) }
        rowAudioInternal.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveAudioSource(ScreenRecordService.AUDIO_INTERNAL)
            }
        }

        btnRequestPermissions.setOnClickListener {
            val missing = getMissingPermissions()
            if (missing.isNotEmpty()) {
                requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
            }
        }
    }

    private fun loadPreferences() {
        val prefs = getSharedPreferences(ScreenRecordService.PREFS_NAME, Context.MODE_PRIVATE)
        val resolution = ScreenRecordService.getSavedResolution(this)
        updateResolutionRadios(resolution)

        val supportsInternal = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        if (!supportsInternal) {
            rowAudioInternal.isEnabled = false
            rowAudioInternal.isClickable = false
            rowAudioInternal.alpha = 0.45f
            tvAudioInternalTitle.setTextColor(getColor(R.color.text_disabled))
            tvAudioInternalDesc.setText(R.string.audio_internal_disabled_desc)
            tvAudioInternalDesc.setTextColor(getColor(R.color.text_disabled))

            // Fallback otomatis jika preferensi sebelumnya internal di Android 9
            if (prefs.getString(ScreenRecordService.KEY_AUDIO_SOURCE, null) == ScreenRecordService.AUDIO_INTERNAL) {
                prefs.edit().putString(ScreenRecordService.KEY_AUDIO_SOURCE, ScreenRecordService.AUDIO_MIC).apply()
            }
        }

        val audioSource = ScreenRecordService.getSavedAudioSource(this)
        updateAudioRadios(audioSource)
    }

    private fun saveResolution(resolution: String) {
        getSharedPreferences(ScreenRecordService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(ScreenRecordService.KEY_RESOLUTION, resolution)
            .apply()
        updateResolutionRadios(resolution)
    }

    private fun saveAudioSource(source: String) {
        val effective = if (source == ScreenRecordService.AUDIO_INTERNAL && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            ScreenRecordService.AUDIO_MIC
        } else {
            source
        }
        getSharedPreferences(ScreenRecordService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(ScreenRecordService.KEY_AUDIO_SOURCE, effective)
            .apply()
        updateAudioRadios(effective)
    }

    private fun updateResolutionRadios(resolution: String) {
        rbRes720p.isChecked = resolution == ScreenRecordService.RES_720P
        rbRes1080p.isChecked = resolution == ScreenRecordService.RES_1080P
    }

    private fun updateAudioRadios(source: String) {
        rbAudioNone.isChecked = source == ScreenRecordService.AUDIO_NONE
        rbAudioMic.isChecked = source == ScreenRecordService.AUDIO_MIC
        rbAudioInternal.isChecked = source == ScreenRecordService.AUDIO_INTERNAL
    }

    private fun updateRecordingStatus(recording: Boolean) {
        if (recording) {
            tvStatusPill.setText(R.string.status_recording)
            tvStatusPill.setTextColor(getColor(R.color.accent_red))
            tvStatusPill.setBackgroundResource(R.drawable.bg_status_pill_recording)
            btnRecordToggle.setText(R.string.btn_stop_now)
        } else {
            tvStatusPill.setText(R.string.status_ready)
            tvStatusPill.setTextColor(getColor(R.color.accent_green))
            tvStatusPill.setBackgroundResource(R.drawable.bg_status_pill)
            btnRecordToggle.setText(R.string.btn_start_now)
        }
    }

    private fun refreshPermissionUi() {
        val micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        applyPermBadge(tvPermMicStatus, micGranted)

        val needNotif = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        rowPermNotif.visibility = if (needNotif) View.VISIBLE else View.GONE
        val notifGranted = !needNotif ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (needNotif) applyPermBadge(tvPermNotifStatus, notifGranted)

        val needStorage = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        rowPermStorage.visibility = if (needStorage) View.VISIBLE else View.GONE
        val storageGranted = !needStorage ||
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        if (needStorage) applyPermBadge(tvPermStorageStatus, storageGranted)

        val allGranted = micGranted && notifGranted && storageGranted
        btnRequestPermissions.visibility = if (allGranted) View.GONE else View.VISIBLE
        tvAllPermissionsOk.visibility = if (allGranted) View.VISIBLE else View.GONE
    }

    private fun applyPermBadge(badge: TextView, granted: Boolean) {
        if (granted) {
            badge.setText(R.string.perm_granted)
            badge.setTextColor(getColor(R.color.accent_green))
            badge.setBackgroundResource(R.drawable.bg_status_pill)
        } else {
            badge.setText(R.string.perm_denied)
            badge.setTextColor(getColor(R.color.accent_amber))
            badge.setBackgroundResource(R.drawable.bg_status_pill_amber)
        }
    }

    private fun getMissingPermissions(): List<String> {
        val list = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            list.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list
    }

    private fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val statusBarManager = getSystemService(StatusBarManager::class.java)
            val componentName = ComponentName(this, ScreenRecordTileService::class.java)
            statusBarManager?.requestAddTileService(
                componentName,
                getString(R.string.tile_label),
                Icon.createWithResource(this, R.drawable.ic_qs_record),
                mainExecutor
            ) { resultCode ->
                val messageRes = when (resultCode) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> R.string.btn_tile_added_toast
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> R.string.btn_tile_added
                    else -> R.string.btn_tile_hint_toast
                }
                Toast.makeText(this, messageRes, Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, R.string.btn_tile_hint_toast, Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            refreshPermissionUi()
        }
    }
}
