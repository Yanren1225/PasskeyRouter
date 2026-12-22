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
        private const val REQ_CODE_AUTO_UNLOCK = 0x504B

        private fun log(msg: String) {
            XposedBridge.log("$TAG $msg")
        }
    }

    private val prefsLock = Any()

    @Volatile
    private var lastCredManOnlyAuthActions: Boolean = false

    @Volatile
    private var autoUnlockInFlight: Boolean = false

    @Volatile
    private var autoUnlockStartedAtMs: Long = 0L

    @Volatile
    private var latestBeginGetRequest: android.os.Parcelable? = null

    private fun isAutoUnlockActive(): Boolean {
        if (!autoUnlockInFlight) return false
        if (System.currentTimeMillis() - autoUnlockStartedAtMs > 30_000L) {
            autoUnlockInFlight = false
            return false
        }
        return true
    }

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
                                    // Avoid forcing mIsPrimary=true: on HyperOS OS4.0 MiuiCredentialManager,
                                    // PRIMARY_SELECTION immediately closes (cancelCode=3) when Bitwarden is
                                    // locked and returns an authenticationAction with an empty credential list.
                                    forcePrimary(item, false)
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

        val providerGetSessionCls = XposedHelpers.findClassIfExists(
            "com.android.server.credentials.ProviderGetSession",
            cl
        )
        if (providerGetSessionCls != null) {
            XposedBridge.hookAllConstructors(providerGetSessionCls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val req = runCatching {
                        XposedHelpers.getObjectField(param.thisObject, "mProviderRequest") as? android.os.Parcelable
                    }.getOrNull()
                        ?: param.args?.firstOrNull {
                            it != null && it.javaClass.name == "android.service.credentials.BeginGetCredentialRequest"
                        } as? android.os.Parcelable
                    if (req != null && req.javaClass.name == "android.service.credentials.BeginGetCredentialRequest") {
                        latestBeginGetRequest = req
                        log("Captured BeginGetCredentialRequest from ProviderGetSession")
                    }
                }
            })
            log("Hooked ProviderGetSession constructors for BeginGetCredentialRequest")
        }

        // Attach captured BeginGetCredentialRequest to CredentialSelectorActivity intent
        val credManUiCls = XposedHelpers.findClassIfExists(
            "com.android.server.credentials.CredentialManagerUi",
            cl
        )
        if (credManUiCls != null) {
            XposedBridge.hookAllMethods(credManUiCls, "createPendingIntent", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val beginReq = latestBeginGetRequest ?: return
                    param.args?.forEach { arg ->
                        if (arg is Intent) {
                            arg.putExtra("android.service.credentials.extra.BEGIN_GET_CREDENTIAL_REQUEST", beginReq)
                            log("Injected BEGIN_GET_CREDENTIAL_REQUEST into CredentialManagerUi.createPendingIntent")
                        }
                    }
                }
            })
        }
        val intentFactoryCls = XposedHelpers.findClassIfExists(
            "android.credentials.selection.IntentFactory",
            cl
        )
        if (intentFactoryCls != null) {
            listOf("createCredentialSelectorIntent", "createCredentialSelectorIntentForCredMan").forEach { name ->
                val hooked = XposedBridge.hookAllMethods(intentFactoryCls, name, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val intent = param.result as? Intent ?: return
                        val beginReq = latestBeginGetRequest ?: return
                        intent.putExtra("android.service.credentials.extra.BEGIN_GET_CREDENTIAL_REQUEST", beginReq)
                        log("Injected BEGIN_GET_CREDENTIAL_REQUEST into $name intent (extras=${intent.extras?.keySet()})")
                    }
                })
                if (hooked.isNotEmpty()) {
                    log("Hooked IntentFactory.$name (${hooked.size} overloads)")
                }
            }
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
                    val enabledStats = logProviderDataList(intent, "android.credentials.selection.extra.ENABLED_PROVIDER_DATA_LIST", "ENABLED")
                    logProviderDataList(intent, "android.credentials.selection.extra.DISABLED_PROVIDER_DATA_LIST", "DISABLED")
                    lastCredManOnlyAuthActions = enabledStats.creds == 0 && enabledStats.auths > 0
                    if (lastCredManOnlyAuthActions) {
                        log("CredMan UI detected locked/auth-only provider (creds=0, auths=${enabledStats.auths})")
                        val isFreshLaunch = param.args?.firstOrNull() == null
                        val authIntent = enabledStats.firstAuthPendingIntent
                        if (isFreshLaunch && authIntent != null && act.javaClass.name == "com.android.credentialmanager.CredentialSelectorActivity") {
                            log("CredMan UI scheduling locked provider unlock PendingIntent: $authIntent")
                            autoUnlockInFlight = true
                            autoUnlockStartedAtMs = System.currentTimeMillis()
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                runCatching {
                                    val optionsBundle = if (Build.VERSION.SDK_INT >= 34) {
                                        android.app.ActivityOptions.makeBasic().apply {
                                            // MODE_BACKGROUND_ACTIVITY_START_ALLOWED (1)
                                            setPendingIntentBackgroundActivityStartMode(1)
                                        }.toBundle()
                                    } else {
                                        null
                                    }
                                    val fillInIntent = buildUnlockFillInIntent(act.intent)
                                    act.startIntentSenderForResult(
                                        authIntent.intentSender,
                                        REQ_CODE_AUTO_UNLOCK,
                                        fillInIntent,
                                        0,
                                        0,
                                        0,
                                        optionsBundle
                                    )
                                    log("CredMan UI unlock startIntentSenderForResult() succeeded (posted, fillIn=${fillInIntent.extras?.keySet()})")
                                }.onFailure { err ->
                                    autoUnlockInFlight = false
                                    log("CredMan UI unlock startIntentSenderForResult() failed: ${err.message}")
                                }
                            }
                        } else {
                            log("CredMan UI skipped auto-unlock: fresh=$isFreshLaunch, hasIntent=${authIntent != null}, act=${act.javaClass.name}")
                        }
                    }
                }
            }
        )

        val screenStateClass = XposedHelpers.findClassIfExists(
            "com.android.credentialmanager.getflow.GetScreenState",
            cl
        )
        val allSignInOptions = screenStateClass?.let { cls ->
            runCatching {
                @Suppress("UNCHECKED_CAST")
                java.lang.Enum.valueOf(cls as Class<out Enum<*>>, "ALL_SIGN_IN_OPTIONS")
            }.getOrNull()
        }

        if (allSignInOptions != null) {
            listOf(
                "com.android.credentialmanager.getflow.GetModelKt",
                "com.android.credentialmanager.getflow.GetMiCredentialComponentsKt",
                "com.android.credentialmanager.getflow.GetCredentialComponentsKt"
            ).forEach { targetClsName ->
                val cls = XposedHelpers.findClassIfExists(targetClsName, cl) ?: return@forEach
                val hooked = XposedBridge.hookAllMethods(
                    cls,
                    "toGetScreenState",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val current = param.result?.toString()
                            if (lastCredManOnlyAuthActions && current == "PRIMARY_SELECTION") {
                                log("Override $targetClsName.toGetScreenState: PRIMARY_SELECTION -> ALL_SIGN_IN_OPTIONS (auth-only)")
                                param.result = allSignInOptions
                            }
                        }
                    }
                )
                if (hooked.isNotEmpty()) {
                    log("Hooked $targetClsName.toGetScreenState (${hooked.size} overloads)")
                }
            }
        } else {
            log("GetScreenState.ALL_SIGN_IN_OPTIONS not found")
        }

        // Prevent MiuiCredentialManager from cancelling & closing the selector while Bitwarden unlock is running
        val repoClass = XposedHelpers.findClassIfExists(
            "com.android.credentialmanager.CredentialManagerRepo",
            cl
        )
        if (repoClass != null) {
            val hooked = XposedBridge.hookAllMethods(
                repoClass,
                "sendCancellationCode",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isAutoUnlockActive()) {
                            log("Suppressing CredentialManagerRepo.sendCancellationCode(${param.args?.firstOrNull()}) while unlock is in flight")
                            param.result = null
                        }
                    }
                }
            )
            if (hooked.isNotEmpty()) {
                log("Hooked CredentialManagerRepo.sendCancellationCode (${hooked.size} overloads)")
            }
        }

        XposedBridge.hookAllMethods(
            Activity::class.java,
            "finish",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    if (act.javaClass.name == "com.android.credentialmanager.CredentialSelectorActivity" && isAutoUnlockActive()) {
                        log("Suppressing CredentialSelectorActivity.finish() while unlock is in flight")
                        param.result = null
                    }
                }
            }
        )

        XposedBridge.hookAllMethods(
            Activity::class.java,
            "onActivityResult",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    if (act.javaClass.name != "com.android.credentialmanager.CredentialSelectorActivity") return
                    val reqCode = param.args?.getOrNull(0) as? Int ?: return
                    if (reqCode != REQ_CODE_AUTO_UNLOCK) return
                    val resultCode = param.args?.getOrNull(1) as? Int ?: 0
                    val data = param.args?.getOrNull(2) as? Intent
                    autoUnlockInFlight = false
                    val keys = data?.extras?.keySet()?.joinToString(",")
                    log("CredMan UI auto-unlock onActivityResult: resultCode=$resultCode, extras=[$keys]")
                    // Let CredentialSelectorActivity close cleanly after returning from Bitwarden unlock
                    // so the user lands back on the calling app (e.g. Discord) instead of Bitwarden.
                    runCatching {
                        val rr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            act.intent?.getParcelableExtra("android.credentials.selection.extra.RESULT_RECEIVER", android.os.ResultReceiver::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            act.intent?.getParcelableExtra<android.os.ResultReceiver>("android.credentials.selection.extra.RESULT_RECEIVER")
                        }
                        if (rr != null && resultCode == Activity.RESULT_OK) {
                            // Cancel code 3 (UI aborted) or let user tap once; either way return to caller app cleanly
                            log("CredMan UI auto-unlock succeeded; finishing selector to return to caller")
                        }
                    }
                    act.finish()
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

    private data class ProviderDataStats(val creds: Int, val auths: Int, val firstAuthPendingIntent: android.app.PendingIntent? = null)

    private fun logProviderDataList(intent: Intent, extraKey: String, label: String): ProviderDataStats {
        val list = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(extraKey, Any::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<android.os.Parcelable>(extraKey)
            }
        }.getOrNull() ?: runCatching {
            @Suppress("DEPRECATION")
            intent.extras?.get(extraKey) as? List<*>
        }.getOrNull() ?: return ProviderDataStats(0, 0)

        if (list.isEmpty()) {
            log("CredMan UI $label providers: []")
            return ProviderDataStats(0, 0, null)
        }
        var totalCreds = 0
        var totalAuths = 0
        var firstAuthPi: android.app.PendingIntent? = null
        val summary = list.joinToString("; ") { item ->
            if (item == null) return@joinToString "null"
            val comp = runCatching { XposedHelpers.callMethod(item, "getComponentName") }.getOrNull()
            val creds = runCatching { (XposedHelpers.callMethod(item, "getCredentialEntries") as? Collection<*>)?.size }.getOrNull() ?: 0
            val authEntries = runCatching { XposedHelpers.callMethod(item, "getAuthenticationEntries") as? Collection<*> }.getOrNull()
            val auths = authEntries?.size ?: 0
            if (firstAuthPi == null && !authEntries.isNullOrEmpty()) {
                val firstEntry = authEntries.firstOrNull()
                val slice = runCatching { XposedHelpers.callMethod(firstEntry, "getSlice") as? android.app.slice.Slice }.getOrNull()
                firstAuthPi = slice?.items?.firstOrNull { it.format == android.app.slice.SliceItem.FORMAT_ACTION }?.action
            }
            val actions = runCatching { (XposedHelpers.callMethod(item, "getActionChips") as? Collection<*>)?.size }.getOrNull()
            val hasRemote = runCatching { XposedHelpers.callMethod(item, "getRemoteEntry") != null }.getOrNull()
            totalCreds += creds
            totalAuths += auths
            "$comp(creds=$creds, auths=$auths, actions=$actions, remote=$hasRemote)"
        }
        log("CredMan UI $label providers (${list.size}): [$summary]")
        return ProviderDataStats(totalCreds, totalAuths, firstAuthPi)
    }

    private fun buildUnlockFillInIntent(selectorIntent: Intent?): Intent {
        val fillIn = Intent()
        if (selectorIntent == null) return fillIn
        val reqInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                selectorIntent.getParcelableExtra("android.credentials.selection.extra.REQUEST_INFO", android.os.Parcelable::class.java)
            } else {
                @Suppress("DEPRECATION")
                selectorIntent.getParcelableExtra<android.os.Parcelable>("android.credentials.selection.extra.REQUEST_INFO")
            }
        }.getOrNull() ?: return fillIn

        // Pass the original GetCredentialRequest / BeginGetCredentialRequest if exposed by RequestInfo
        val getReq = runCatching { XposedHelpers.callMethod(reqInfo, "getGetCredentialRequest") as? android.os.Parcelable }.getOrNull()
        if (getReq != null) {
            fillIn.putExtra("android.service.credentials.extra.GET_CREDENTIAL_REQUEST", getReq)
        }
        val beginGetReq = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                selectorIntent.getParcelableExtra("android.service.credentials.extra.BEGIN_GET_CREDENTIAL_REQUEST", android.os.Parcelable::class.java)
            } else {
                @Suppress("DEPRECATION")
                selectorIntent.getParcelableExtra<android.os.Parcelable>("android.service.credentials.extra.BEGIN_GET_CREDENTIAL_REQUEST")
            }
        }.getOrNull()
            ?: runCatching { XposedHelpers.callMethod(reqInfo, "getBeginGetCredentialRequest") as? android.os.Parcelable }.getOrNull()
        if (beginGetReq != null) {
            fillIn.putExtra("android.service.credentials.extra.BEGIN_GET_CREDENTIAL_REQUEST", beginGetReq)
        }
        val pkgName = runCatching { XposedHelpers.callMethod(reqInfo, "getPackageName") as? String }.getOrNull()
        val reqMethods = runCatching {
            reqInfo.javaClass.methods
                .map { it.name }
                .filter { it.startsWith("get") && it.contains("Req", ignoreCase = true) }
                .distinct()
                .sorted()
                .joinToString(",")
        }.getOrNull()
        log("buildUnlockFillInIntent: pkg=$pkgName, getReq=${getReq != null}, beginGetReq=${beginGetReq != null}, reqMethods=[$reqMethods]")
        return fillIn
    }
}
