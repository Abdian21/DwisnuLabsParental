package com.dwisnulabs.agent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle

/**
 * Activity transparan untuk meminta izin rekam layar (MediaProjection).
 * Dialog sistem muncul di HP anak; sekali diizinkan, token izin disimpan
 * dan berbagi layar bisa dimulai tanpa dialog lagi selama proses agent hidup.
 */
class ScreenShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(
            mgr.createScreenCaptureIntent(),
            ScreenShareManager.REQUEST_CODE_SCREEN_SHARE
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ScreenShareManager.REQUEST_CODE_SCREEN_SHARE) {
            val deviceId = intent.getStringExtra("deviceId") ?: ""
            ScreenShareManager.onProjectionGranted(this, deviceId, resultCode, data)
        }
        finish()
    }
}
