package ren.imyan.passkeyrouter

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable

data class InstalledProvider(
    val packageName: String,
    val serviceClassName: String,
    val label: String,
    val icon: Drawable?
)

data class KnownPreset(
    val label: String,
    val packageName: String,
    val serviceClassName: String
)

object ProviderScanner {

    val KNOWN_PRESETS: List<KnownPreset> = listOf(
        KnownPreset(
            label = "Bitwarden",
            packageName = "com.x8bit.bitwarden",
            serviceClassName = "com.x8bit.bitwarden.Autofill.CredentialProviderService"
        ),
        KnownPreset(
            label = "Bitwarden Beta",
            packageName = "com.x8bit.bitwarden.beta",
            serviceClassName = "com.x8bit.bitwarden.Autofill.CredentialProviderService"
        ),
        KnownPreset(
            label = "1Password",
            packageName = "com.onepassword.android",
            serviceClassName = ""
        ),
        KnownPreset(
            label = "KeePassDX",
            packageName = "com.kunzisoft.keepass.free",
            serviceClassName = ""
        ),
        KnownPreset(
            label = "Proton Pass",
            packageName = "proton.android.pass",
            serviceClassName = ""
        ),
        KnownPreset(
            label = "Keepass2Android",
            packageName = "keepass2android.keepass2android",
            serviceClassName = ""
        ),
        KnownPreset(
            label = "Enpass",
            packageName = "io.enpass.app",
            serviceClassName = ""
        ),
        KnownPreset(
            label = "Dashlane",
            packageName = "com.dashlane",
            serviceClassName = ""
        ),
        KnownPreset(
            label = "Keeper",
            packageName = "com.callpod.android_apps.keeper",
            serviceClassName = ""
        )
    )

    private val EXCLUDED_PACKAGES = setOf(
        RouterConfig.PKG_MIUI_PASSWORDS,
        RouterConfig.PKG_GMS
    )

    fun scanInstalledProviders(pm: PackageManager): List<InstalledProvider> {
        val intent = Intent(RouterConfig.CREDENTIAL_PROVIDER_SERVICE_ACTION)
        val flags = PackageManager.ResolveInfoFlags.of(PackageManager.GET_META_DATA.toLong())
        val resolveInfos = runCatching { pm.queryIntentServices(intent, flags) }.getOrDefault(emptyList())

        val seen = HashSet<String>()
        val providers = ArrayList<InstalledProvider>(resolveInfos.size)

        for (resolveInfo in resolveInfos) {
            val info = resolveInfo.serviceInfo ?: continue
            val pkg = info.packageName?.takeIf { it.isNotBlank() } ?: continue
            val cls = info.name?.takeIf { it.isNotBlank() } ?: continue
            if (pkg in EXCLUDED_PACKAGES) continue

            val key = "$pkg/$cls"
            if (!seen.add(key)) continue

            val label = runCatching {
                info.applicationInfo?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
                    ?: info.loadLabel(pm).toString().takeIf { it.isNotBlank() }
                    ?: pkg
            }.getOrDefault(pkg)

            val icon = runCatching {
                info.applicationInfo?.loadIcon(pm) ?: info.loadIcon(pm)
            }.getOrNull()

            providers.add(
                InstalledProvider(
                    packageName = pkg,
                    serviceClassName = cls,
                    label = label,
                    icon = icon
                )
            )
        }

        return providers.sortedBy { it.label.lowercase() }
    }

    fun findServiceForPackage(pm: PackageManager, packageName: String): String? {
        if (packageName.isBlank()) return null
        val intent = Intent(RouterConfig.CREDENTIAL_PROVIDER_SERVICE_ACTION).setPackage(packageName)
        val flags = PackageManager.ResolveInfoFlags.of(PackageManager.GET_META_DATA.toLong())
        val resolveInfos = runCatching { pm.queryIntentServices(intent, flags) }.getOrDefault(emptyList())
        return resolveInfos
            .asSequence()
            .mapNotNull { it.serviceInfo }
            .firstOrNull { it.packageName == packageName && !it.name.isNullOrBlank() }
            ?.name
    }
}
