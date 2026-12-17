package ren.imyan.passkeyrouter

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences

object RouterConfig {
    const val MODULE_PACKAGE = "ren.imyan.passkeyrouter"
    const val PREFS_NAME = "passkey_router_prefs"

    const val KEY_ENABLED = "enabled"
    const val KEY_TARGET_PACKAGE = "target_package"
    const val KEY_TARGET_SERVICE = "target_service"
    const val KEY_TARGET_LABEL = "target_label"

    const val DEFAULT_TARGET_PACKAGE = "com.x8bit.bitwarden"
    const val DEFAULT_TARGET_SERVICE = "com.x8bit.bitwarden.Autofill.CredentialProviderService"
    const val DEFAULT_TARGET_LABEL = "Bitwarden"

    const val PKG_ANDROID = "android"
    const val PKG_GMS = "com.google.android.gms"
    const val PKG_CREDMAN_UI = "com.android.credentialmanager"
    const val PKG_SCANNER = "com.xiaomi.scanner"
    const val PKG_CAMERA = "com.android.camera"
    const val PKG_MIUI_PASSWORDS = "com.miui.passwords"

    const val GMS_GPM_SERVICE =
        "com.google.android.gms.auth.api.credentials.credman.service.PasswordAndPasskeyService"
    const val GMS_QR_BOUNCE_ACTIVITY =
        "com.google.android.gms.fido.authenticator.ui.QRBounceActivity"

    const val CREDENTIAL_PROVIDER_SERVICE_ACTION =
        "android.service.credentials.CredentialProviderService"

    data class ConfigSnapshot(
        val enabled: Boolean,
        val targetPackage: String,
        val targetService: String,
        val targetLabel: String
    ) {
        val targetComponent: ComponentName?
            get() = if (targetPackage.isNotBlank() && targetService.isNotBlank()) {
                ComponentName(targetPackage, targetService)
            } else {
                null
            }
    }

    data class PrefsHandle(
        val prefs: SharedPreferences,
        val isWorldReadable: Boolean
    )

    @Suppress("DEPRECATION", "WorldReadableFiles")
    fun openPrefs(context: Context): PrefsHandle {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE)
            PrefsHandle(prefs, isWorldReadable = true)
        } catch (_: SecurityException) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            PrefsHandle(prefs, isWorldReadable = false)
        }
    }

    fun read(prefs: SharedPreferences): ConfigSnapshot {
        val enabled = prefs.getBoolean(KEY_ENABLED, true)
        val targetPackage = prefs.getString(KEY_TARGET_PACKAGE, DEFAULT_TARGET_PACKAGE)
            ?.trim()
            .orEmpty()
        val targetService = prefs.getString(KEY_TARGET_SERVICE, DEFAULT_TARGET_SERVICE)
            ?.trim()
            .orEmpty()
        val targetLabel = prefs.getString(KEY_TARGET_LABEL, DEFAULT_TARGET_LABEL)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: targetPackage.ifEmpty { DEFAULT_TARGET_LABEL }

        return ConfigSnapshot(
            enabled = enabled,
            targetPackage = targetPackage,
            targetService = targetService,
            targetLabel = targetLabel
        )
    }

    @SuppressLint("ApplySharedPref")
    fun saveTarget(
        prefs: SharedPreferences,
        targetPackage: String,
        targetService: String,
        targetLabel: String
    ) {
        prefs.edit()
            .putString(KEY_TARGET_PACKAGE, targetPackage.trim())
            .putString(KEY_TARGET_SERVICE, targetService.trim())
            .putString(KEY_TARGET_LABEL, targetLabel.trim())
            .commit()
    }

    @SuppressLint("ApplySharedPref")
    fun saveEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, enabled)
            .commit()
    }
}
