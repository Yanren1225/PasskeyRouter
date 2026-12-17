package ren.imyan.passkeyrouter

import android.app.Activity
import android.app.AndroidAppHelper
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MainHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[PasskeyRouter]"

        private fun log(msg: String) {
            XposedBridge.log("$TAG $msg")
        }
    }

    private val prefsLock = Any()

    private val xPrefs: XSharedPreferences? by lazy {
        runCatching {
            XSharedPreferences(RouterConfig.MODULE_PACKAGE, RouterConfig.PREFS_NAME)
        }.getOrNull()
    }

    private fun defaultConfig(): RouterConfig.ConfigSnapshot = RouterConfig.ConfigSnapshot(
        enabled = true,
        targetPackage = RouterConfig.DEFAULT_TARGET_PACKAGE,
        targetService = RouterConfig.DEFAULT_TARGET_SERVICE,
        targetLabel = RouterConfig.DEFAULT_TARGET_LABEL
    )

    private fun loadConfig(): RouterConfig.ConfigSnapshot {
        val prefs = xPrefs ?: return defaultConfig()
        return runCatching {
            synchronized(prefsLock) {
                if (prefs.hasFileChanged()) {
                    prefs.reload()
                }
                RouterConfig.read(prefs)
            }
        }.getOrElse {
            defaultConfig()
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when (lpparam.packageName) {
            RouterConfig.PKG_ANDROID -> hookSystemServer(lpparam.classLoader)
            RouterConfig.PKG_GMS -> hookGms(lpparam.classLoader)
            RouterConfig.PKG_SCANNER, RouterConfig.PKG_CAMERA ->
                hookScannerAndCamera(lpparam.classLoader, lpparam.packageName)
            RouterConfig.PKG_CREDMAN_UI -> hookCredManUi(lpparam.classLoader)
        }
    }

    /**
     * 层 1：system_server 中的 CredentialManagerService
     * - 提升用户配置的目标密码管理器为 Primary Provider
     * - 在凭据会话初始化时剔除小米密码管理与 GPM（保留 GMS RemoteService 以维持 caBLE 跨设备通道）
     */
    private fun hookSystemServer(cl: ClassLoader) {
        log("Hooking system_server CredentialManager...")

        val factoryClass = XposedHelpers.findClassIfExists(
            "android.service.credentials.CredentialProviderInfoFactory",
            cl
        )
        if (factoryClass != null) {
            XposedBridge.hookAllMethods(
                factoryClass,
                "getCredentialProviderServices",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val config = loadConfig()
                        val list = param.result as? MutableList<*> ?: return
                        val isTarget = resolveTargetMatcher(list, config) ?: return

                        val filtered = ArrayList<Any>()
                        for (item in list) {
                            if (item == null) continue
                            val pkg = getProviderPackage(item)
                            val cls = getProviderClass(item)

                            when {
                                isTarget(item) -> {
                                    forcePrimary(item, true)
                                    filtered.add(0, item)
                                }
                                pkg == RouterConfig.PKG_MIUI_PASSWORDS -> {
                                    log("Drop XiaomiCredentialProviderService from system provider list")
                                }
                                pkg == RouterConfig.PKG_GMS && cls == RouterConfig.GMS_GPM_SERVICE -> {
                                    log("Drop GMS PasswordAndPasskeyService (keep RemoteService)")
                                }
                                else -> {
                                    forcePrimary(item, false)
                                    filtered.add(item)
                                }
                            }
                        }
                        param.result = filtered
                    }
                }
            )
            log("Hooked CredentialProviderInfoFactory.getCredentialProviderServices")
        }

        val implClass = XposedHelpers.findClassIfExists(
            "com.android.server.credentials.CredentialManagerServiceImpl",
            cl
        )
        if (implClass != null) {
            listOf("initiateProviderSessions", "initiateProviderSessionsWithService").forEach { methodName ->
                XposedBridge.hookAllMethods(implClass, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val config = loadConfig()
                        if (!config.enabled || config.targetPackage.isBlank()) return

                        param.args?.forEachIndexed { idx, arg ->
                            if (arg is List<*>) {
                                val isTarget = resolveTargetMatcher(arg, config)
                                if (isTarget != null) {
                                    val filtered = arg.filter { item ->
                                        if (isTarget(item)) return@filter true
                                        val pkg = getProviderPackage(item)
                                        val cls = getProviderClass(item)
                                        pkg != RouterConfig.PKG_MIUI_PASSWORDS &&
                                            !(pkg == RouterConfig.PKG_GMS && cls == RouterConfig.GMS_GPM_SERVICE)
                                    }
                                    param.args[idx] = filtered
                                    log("$methodName filtered providers (${config.targetLabel}): ${arg.size} -> ${filtered.size}")
                                }
                            }
                        }
                    }
                })
            }
            log("Hooked CredentialManagerServiceImpl session initiation")
        }

        listOf(
            "com.android.server.credentials.GetRequestSession",
            "com.android.server.credentials.CreateRequestSession"
        ).forEach { sessionName ->
            val cls = XposedHelpers.findClassIfExists(sessionName, cl) ?: return@forEach
            XposedBridge.hookAllConstructors(cls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val appInfo = runCatching {
                        XposedHelpers.getObjectField(param.thisObject, "mClientAppInfo")
                    }.getOrNull()
                    log("New $sessionName created, client=$appInfo")
                }
            })
        }
    }

    /**
     * 层 2：GMS 跨设备认证请求放开 Provider 白名单限制
     */
    private fun hookGms(cl: ClassLoader) {
        log("Hooking GMS CredentialManager client...")

        val optionBuilderClass = XposedHelpers.findClassIfExists(
            "android.credentials.CredentialOption\$Builder",
            cl
        )
        if (optionBuilderClass != null) {
            XposedBridge.hookAllMethods(
                optionBuilderClass,
                "setIsSystemProviderRequired",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val config = loadConfig()
                        if (!config.enabled || config.targetPackage.isBlank()) return
                        if (param.args.isNotEmpty() && param.args[0] == true) {
                            log("GMS setIsSystemProviderRequired(true) -> false")
                            param.args[0] = false
                        }
                    }
                }
            )
            XposedBridge.hookAllMethods(
                optionBuilderClass,
                "setAllowedProviders",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val config = loadConfig()
                        val targetComponent = resolveTargetComponent(config) ?: return
                        val set = param.args.firstOrNull() as? Set<*> ?: return
                        if (set.isNotEmpty()) {
                            val newSet = LinkedHashSet<Any?>(set)
                            newSet.add(targetComponent)
                            param.args[0] = newSet
                            log("GMS setAllowedProviders injected ${config.targetLabel}: $newSet")
                        }
                    }
                }
            )
        }

        val credManClass = XposedHelpers.findClassIfExists(
            "android.credentials.CredentialManager",
            cl
        )
        if (credManClass != null) {
            listOf("getCredential", "createCredential").forEach { method ->
                XposedBridge.hookAllMethods(credManClass, method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val config = loadConfig()
                        if (!config.enabled || config.targetPackage.isBlank()) return
                        val targetComponent = resolveTargetComponent(config)
                        log("GMS calling CredentialManager.$method")
                        param.args?.forEach { arg ->
                            relaxRequestObject(arg, targetComponent, config.targetLabel)
                        }
                    }
                })
            }
        }
    }

    /**
     * 层 3：小米扫一扫 / 相机扫描 FIDO:/ 二维码时，防止跳入小米自带密码流程
     */
    private fun hookScannerAndCamera(cl: ClassLoader, pkgName: String) {
        log("Hooking $pkgName FIDO intent routing...")

        val intentHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val config = loadConfig()
                if (!config.enabled || config.targetPackage.isBlank()) return

                val intent = param.args?.firstOrNull { it is Intent } as? Intent ?: return
                val dataStr = intent.dataString
                val action = intent.action
                val targetPkg = intent.component?.packageName ?: intent.`package`

                val isFidoUri = dataStr != null &&
                    (dataStr.startsWith("FIDO:/", ignoreCase = true) ||
                        dataStr.startsWith("fido:", ignoreCase = true))
                val isMiuiFido = targetPkg == RouterConfig.PKG_MIUI_PASSWORDS &&
                    action != null && action.contains("FIDO", ignoreCase = true)

                if (isFidoUri) {
                    log("$pkgName intercepted FIDO URI intent: action=$action, target=$targetPkg")
                    intent.action = Intent.ACTION_VIEW
                    intent.data = Uri.parse(dataStr)
                    intent.setPackage(null)
                    intent.component = ComponentName(
                        RouterConfig.PKG_GMS,
                        RouterConfig.GMS_QR_BOUNCE_ACTIVITY
                    )
                    intent.addCategory(Intent.CATEGORY_DEFAULT)
                } else if (isMiuiFido) {
                    log("$pkgName blocked MIUI FIDO intent: action=$action, extras=${intent.extras}")
                }
            }
        }

        XposedBridge.hookAllMethods(Activity::class.java, "startActivityForResult", intentHook)
        XposedBridge.hookAllMethods(ContextWrapper::class.java, "startActivity", intentHook)
    }

    /**
     * 层 4：MiuiCredentialManager UI 诊断日志
     */
    private fun hookCredManUi(cl: ClassLoader) {
        log("Hooking MiuiCredentialManager UI...")
        XposedBridge.hookAllMethods(
            Activity::class.java,
            "onCreate",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    val intent = act.intent ?: return
                    val keys = intent.extras?.keySet()?.joinToString(",")
                    log("CredMan UI Activity=${act.javaClass.name}, action=${intent.action}, extras=[$keys]")
                }
            }
        )
    }

    private fun resolveTargetMatcher(
        items: Iterable<*>,
        config: RouterConfig.ConfigSnapshot
    ): ((Any?) -> Boolean)? {
        if (!config.enabled || config.targetPackage.isBlank()) return null

        val exactMatch: (Any?) -> Boolean = { item ->
            val pkg = getProviderPackage(item)
            val cls = getProviderClass(item)
            pkg == config.targetPackage &&
                (config.targetService.isBlank() || cls == config.targetService)
        }
        if (items.any(exactMatch)) return exactMatch

        if (config.targetService.isNotBlank()) {
            val packageMatch: (Any?) -> Boolean = { item ->
                getProviderPackage(item) == config.targetPackage
            }
            if (items.any(packageMatch)) return packageMatch
        }

        return null
    }

    private fun resolveTargetComponent(config: RouterConfig.ConfigSnapshot): ComponentName? {
        if (!config.enabled || config.targetPackage.isBlank()) return null
        config.targetComponent?.let { return it }

        return runCatching {
            val pm = AndroidAppHelper.currentApplication()?.packageManager ?: return@runCatching null
            val intent = Intent(RouterConfig.CREDENTIAL_PROVIDER_SERVICE_ACTION)
                .setPackage(config.targetPackage)
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, 0)
            }
            val serviceInfo = resolveInfos.firstOrNull()?.serviceInfo ?: return@runCatching null
            ComponentName(serviceInfo.packageName, serviceInfo.name)
        }.getOrNull()
    }

    private fun getProviderPackage(info: Any?): String? {
        if (info == null) return null
        return runCatching {
            val comp = XposedHelpers.callMethod(info, "getComponentName") as? ComponentName
            comp?.packageName
        }.getOrElse {
            runCatching {
                val svc = XposedHelpers.callMethod(info, "getServiceInfo")
                XposedHelpers.getObjectField(svc, "packageName") as? String
            }.getOrNull()
        }
    }

    private fun getProviderClass(info: Any?): String? {
        if (info == null) return null
        return runCatching {
            val comp = XposedHelpers.callMethod(info, "getComponentName") as? ComponentName
            comp?.className
        }.getOrNull()
    }

    private fun forcePrimary(info: Any, primary: Boolean) {
        runCatching {
            XposedHelpers.setBooleanField(info, "mIsPrimary", primary)
        }
    }

    private fun relaxRequestObject(
        req: Any?,
        targetComponent: ComponentName?,
        targetLabel: String
    ) {
        if (req == null) return
        val name = req.javaClass.name
        if (name == "android.credentials.GetCredentialRequest") {
            val options = runCatching {
                XposedHelpers.callMethod(req, "getCredentialOptions") as? List<*>
            }.getOrNull() ?: return
            for (opt in options) {
                if (opt == null) continue
                runCatching {
                    XposedHelpers.setBooleanField(opt, "mIsSystemProviderRequired", false)
                }
                if (targetComponent != null) {
                    runCatching {
                        val allowed = XposedHelpers.getObjectField(opt, "mAllowedProviders") as? Set<*>
                        if (!allowed.isNullOrEmpty()) {
                            val updated = LinkedHashSet<Any?>(allowed)
                            updated.add(targetComponent)
                            XposedHelpers.setObjectField(opt, "mAllowedProviders", updated)
                            log("Relaxed CredentialOption.mAllowedProviders ($targetLabel) -> $updated")
                        }
                    }
                }
            }
        } else if (name == "android.credentials.CreateCredentialRequest") {
            runCatching {
                XposedHelpers.setBooleanField(req, "mIsSystemProviderRequired", false)
            }
        }
    }
}
