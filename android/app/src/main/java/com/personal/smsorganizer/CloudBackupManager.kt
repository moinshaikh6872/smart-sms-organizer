package com.personal.smsorganizer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CloudBackupManager {
    private const val PREFS_NAME = "cloud_backup_prefs"
    private const val KEY_BACKUP_URI = "saved_cloud_uri"
    private const val KEY_BACKUP_PIN = "saved_backup_pin"
    private const val KEY_LAST_SYNC = "last_sync_ts"

    fun saveCloudTarget(context: Context, uri: Uri, pin: String) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {}
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_BACKUP_URI, uri.toString())
            .putString(KEY_BACKUP_PIN, pin)
            .apply()
    }

    fun getSavedCloudUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BACKUP_URI, null) ?: return null
        return Uri.parse(raw)
    }

    fun getLastSyncTime(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_SYNC, 0L)
    }

    fun syncToSavedCloudUri(context: Context, db: LocalSmsDb): Boolean {
        val uri = getSavedCloudUri(context) ?: return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pin = prefs.getString(KEY_BACKUP_PIN, "") ?: ""

        return try {
            val rawJson = db.exportBackupJson()
            val payload = if (pin.isNotEmpty()) encryptPayload(rawJson, pin) else rawJson
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
            }
            prefs.edit().putLong(KEY_LAST_SYNC, System.currentTimeMillis()).apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun restoreFromUri(context: Context, uri: Uri, pin: String, db: LocalSmsDb): Boolean {
        return try {
            val rawText = context.contentResolver.openInputStream(uri)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() } ?: return false

            val jsonText = if (rawText.contains("\"encrypted\":true")) {
                decryptPayload(rawText, pin)
            } else {
                rawText
            }
            db.importBackupJson(jsonText)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun encryptPayload(plainText: String, password: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(password, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

        return JSONObject().apply {
            put("encrypted", true)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("data", Base64.encodeToString(cipherBytes, Base64.NO_WRAP))
        }.toString()
    }

    private fun decryptPayload(envelopeJson: String, password: String): String {
        val env = JSONObject(envelopeJson)
        val salt = Base64.decode(env.getString("salt"), Base64.NO_WRAP)
        val iv = Base64.decode(env.getString("iv"), Base64.NO_WRAP)
        val data = Base64.decode(env.getString("data"), Base64.NO_WRAP)
        val key = deriveKey(password, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return String(cipher.doFinal(data), Charsets.UTF_8)
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, 65536, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }
}
