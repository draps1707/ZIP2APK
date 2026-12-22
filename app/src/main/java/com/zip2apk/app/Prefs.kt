package com.zip2apk.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class Prefs(context: Context) {
    private val prefs: SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "zip2apk_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (_: Exception) {
        context.getSharedPreferences("zip2apk_fallback_prefs", Context.MODE_PRIVATE)
    }

    var pat: String
        get() = prefs.getString("pat", "") ?: ""
        set(value) = prefs.edit().putString("pat", value.trim()).apply()

    var lastRepo: String
        get() = prefs.getString("last_repo", "") ?: ""
        set(value) = prefs.edit().putString("last_repo", value).apply()

    var lastBranch: String
        get() = prefs.getString("last_branch", "") ?: ""
        set(value) = prefs.edit().putString("last_branch", value).apply()

    fun getLastApkMarker(repo: String): String =
        prefs.getString("apk_marker_$repo", "") ?: ""

    fun setLastApkMarker(repo: String, marker: String) {
        prefs.edit().putString("apk_marker_$repo", marker).apply()
    }
}
