package ren.imyan.passkeyrouter

import android.app.Activity
import android.app.AndroidAppHelper
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ResultReceiver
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

    // Covers a slow manual unlock (master password / biometrics / 2FA).
    private val autoUnlockTimeoutMs = 300_000L

    @Volatile
    private var autoUnlockInFlight: Boolean = false

    @Volatile
    private var autoUnlockResultForwarded: Boolean = false

    @Volatile
    private var autoUnlockStartedAtMs: Long = 0L

    @Volatile
    private var pendingUnlockAuth: AuthEntryInfo? = null

    private fun isAutoUnlockActive(): Boolean {
        if (!autoUnlockInFlight) return false
        if (System.currentTimeMillis() - autoUnlockStartedAtMs > autoUnlockTimeoutMs) {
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
     * 层 4：MiuiCredentialManager UI 适配
     * HyperOS OS4.0 的凭据选择器无法处理只有 AuthenticationEntry（提供方已锁定）的状态。
     * 模块用框架为该认证条目准备的 fillInIntent 直接拉起提供方解锁界面，再把
     * BEGIN_GET_CREDENTIAL_RESPONSE 通过 UserSelectionDialogResult 回传给 system_server，
     * 让系统用解锁后的凭据列表重新拉起选择器。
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
                    if (act.javaClass.name != "com.android.credentialmanager.CredentialSelectorActivity") return

                    val enabledStats = logProviderDataList(intent, "android.credentials.selection.extra.ENABLED_PROVIDER_DATA_LIST", "ENABLED")
                    logProviderDataList(intent, "android.credentials.selection.extra.DISABLED_PROVIDER_DATA_LIST", "DISABLED")
                    if (enabledStats.creds != 0 || enabledStats.auths <= 0) return

                    log("CredMan UI detected locked/auth-only provider (creds=0, auths=${enabledStats.auths})")
                    val isFreshLaunch = param.args?.firstOrNull() == null
                    val auth = enabledStats.firstAuth
                    if (!isFreshLaunch || auth == null || auth.pendingIntent == null) {
                        log("CredMan UI skipped auto-unlock: fresh=$isFreshLaunch, hasPendingIntent=${auth?.pendingIntent != null}")
                        return
                    }

                    pendingUnlockAuth = auth
                    autoUnlockInFlight = true
                    autoUnlockStartedAtMs = System.currentTimeMillis()
                    log(
                        "CredMan UI scheduling locked provider unlock: provider=${auth.providerId}, " +
                            "entryKey=${auth.entryKey}, subkey=${auth.entrySubkey}, " +
                            "fillIn=[${auth.fillInIntent?.extras?.keySet()?.joinToString(",")}]"
                    )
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
                            // Use the fill-in intent the framework prepared for this auth entry. It carries
                            // BEGIN_GET_CREDENTIAL_REQUEST, which Bitwarden needs after unlock to produce
                            // its credential list (and therefore a BEGIN_GET_CREDENTIAL_RESPONSE).
                            val fillInIntent = auth.fillInIntent?.let { Intent(it) } ?: Intent()
                            act.startIntentSenderForResult(
                                auth.pendingIntent.intentSender,
                                REQ_CODE_AUTO_UNLOCK,
                                fillInIntent,
                                0,
                                0,
                                0,
                                optionsBundle
                            )
                            log("CredMan UI unlock startIntentSenderForResult() succeeded (posted, fillIn=[${fillInIntent.extras?.keySet()?.joinToString(",")}])")
                        }.onFailure { err ->
                            autoUnlockInFlight = false
                            pendingUnlockAuth = null
                            log("CredMan UI unlock startIntentSenderForResult() failed: ${err.message}")
                        }
                    }
                }
            }
        )

        // Prevent MiuiCredentialManager from cancelling & closing the selector while Bitwarden unlock is running.
        // sendCancellationCode lives on the Kotlin companion object (CredentialManagerRepo$Companion), not
        // on CredentialManagerRepo itself.
        listOf(
            "com.android.credentialmanager.CredentialManagerRepo",
            "com.android.credentialmanager.CredentialManagerRepo\$Companion"
        ).forEach { className ->
            val repoClass = XposedHelpers.findClassIfExists(className, cl) ?: return@forEach
            val hooked = XposedBridge.hookAllMethods(
                repoClass,
                "sendCancellationCode",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isAutoUnlockActive() || autoUnlockResultForwarded) {
                            log("Suppressing ${repoClass.name}.sendCancellationCode(${param.args?.firstOrNull()}) while unlock is in flight")
                            param.result = null
                        }
                    }
                }
            )
            if (hooked.isNotEmpty()) {
                log("Hooked ${repoClass.name}.sendCancellationCode (${hooked.size} overloads)")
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
            "onDestroy",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    if (act.javaClass.name == "com.android.credentialmanager.CredentialSelectorActivity" && autoUnlockResultForwarded) {
                        autoUnlockResultForwarded = false
                        log("CredMan UI selector destroyed; unlock hand-off finished")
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
                    val dataKeys = data?.extras?.keySet()?.joinToString(",")
                    log("CredMan UI auto-unlock onActivityResult: resultCode=$resultCode, dataKeys=[$dataKeys]")
                    if (autoUnlockResultForwarded) {
                        act.finish()
                        return
                    }
                    val forwarded = runCatching { forwardUnlockResult(act, resultCode, data) }
                        .onFailure { log("CredMan UI forwardUnlockResult failed: ${it.message}") }
                        .getOrDefault(false)
                    autoUnlockResultForwarded = true
                    pendingUnlockAuth = null
                    // Return the provider's PendingIntent result to system_server as if the stock
                    // selector ViewModel had launched the provider UI. system_server will then
                    // re-launch the selector with the unlocked credential entries.
                    log("CredMan UI unlock result forwarded=$forwarded; finishing selector")
                    act.finish()
                }
            }
        )
    }

    private fun forwardUnlockResult(act: Activity, resultCode: Int, data: Intent?): Boolean {
        val auth = pendingUnlockAuth ?: run {
            log("forwardUnlockResult: no selected auth entry captured")
            return false
        }
        val providerId = auth.providerId ?: return false
        val entryKey = auth.entryKey ?: return false
        val entrySubkey = auth.entrySubkey ?: return false
        val selectorIntent = act.intent ?: return false
        val requestInfo = selectorIntent.getParcelableExtra(
            "android.credentials.selection.extra.REQUEST_INFO",
            android.os.Parcelable::class.java
        ) ?: return false
        val token = XposedHelpers.callMethod(requestInfo, "getToken") as? IBinder ?: return false
        val resultReceiver = selectorIntent.getParcelableExtra(
            "android.credentials.selection.extra.RESULT_RECEIVER",
            ResultReceiver::class.java
        ) ?: return false
        val finalReceiver = selectorIntent.getParcelableExtra(
            "android.credentials.selection.extra.FINAL_RESPONSE_RECEIVER",
            ResultReceiver::class.java
        )

        val cl = act.classLoader
        val responseCls = XposedHelpers.findClass(
            "android.credentials.selection.ProviderPendingIntentResponse",
            cl
        )
        val response = XposedHelpers.findConstructorExact(
            responseCls,
            Integer.TYPE,
            Intent::class.java
        ).newInstance(resultCode, data)
        val selectionCls = XposedHelpers.findClass(
            "android.credentials.selection.UserSelectionDialogResult",
            cl
        )
        val selection = XposedHelpers.findConstructorExact(
            selectionCls,
            IBinder::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            responseCls
        ).newInstance(token, providerId, entryKey, entrySubkey, response)
        val bundle = Bundle()
        XposedHelpers.callStaticMethod(selectionCls, "addToBundle", selection, bundle)
        if (finalReceiver != null) {
            bundle.putParcelable("android.credentials.selection.extra.FINAL_RESPONSE_RECEIVER", finalReceiver)
        }
        // RESULT_CODE_DIALOG_COMPLETE_WITH_SELECTION (2) expected by CredentialManagerUi.mResultReceiver.
        resultReceiver.send(2, bundle)
        log("forwardUnlockResult: provider=$providerId entryKey=$entryKey subkey=$entrySubkey resultCode=$resultCode hasData=${data != null}")
        return true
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

    private data class AuthEntryInfo(
        val providerId: String?,
        val entryKey: String?,
        val entrySubkey: String?,
        val pendingIntent: android.app.PendingIntent?,
        val fillInIntent: Intent?
    )

    private data class ProviderDataStats(
        val creds: Int,
        val auths: Int,
        val firstAuth: AuthEntryInfo? = null
    )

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
        var firstAuth: AuthEntryInfo? = null
        val summary = list.joinToString("; ") { item ->
            if (item == null) return@joinToString "null"
            val providerId = runCatching {
                XposedHelpers.callMethod(item, "getProviderFlattenedComponentName") as? String
            }.getOrNull()
            val comp = providerId ?: runCatching { XposedHelpers.callMethod(item, "getComponentName") }.getOrNull()
            val creds = runCatching { (XposedHelpers.callMethod(item, "getCredentialEntries") as? Collection<*>)?.size }.getOrNull() ?: 0
            val authEntries = runCatching { XposedHelpers.callMethod(item, "getAuthenticationEntries") as? Collection<*> }.getOrNull()
            val auths = authEntries?.size ?: 0
            if (firstAuth == null && !authEntries.isNullOrEmpty()) {
                val firstEntry = authEntries.firstOrNull()
                val slice = runCatching { XposedHelpers.callMethod(firstEntry, "getSlice") as? android.app.slice.Slice }.getOrNull()
                val pendingIntent = slice?.items
                    ?.firstOrNull { it.format == android.app.slice.SliceItem.FORMAT_ACTION }
                    ?.action
                val fillInIntent = runCatching {
                    XposedHelpers.callMethod(firstEntry, "getFrameworkExtrasIntent") as? Intent
                }.getOrNull()
                val entryKey = runCatching {
                    XposedHelpers.callMethod(firstEntry, "getKey") as? String
                }.getOrNull()
                val entrySubkey = runCatching {
                    XposedHelpers.callMethod(firstEntry, "getSubkey") as? String
                }.getOrNull()
                firstAuth = AuthEntryInfo(providerId, entryKey, entrySubkey, pendingIntent, fillInIntent)
            }
            val actions = runCatching { (XposedHelpers.callMethod(item, "getActionChips") as? Collection<*>)?.size }.getOrNull()
            val hasRemote = runCatching { XposedHelpers.callMethod(item, "getRemoteEntry") != null }.getOrNull()
            totalCreds += creds
            totalAuths += auths
            "$comp(creds=$creds, auths=$auths, actions=$actions, remote=$hasRemote)"
        }
        log("CredMan UI $label providers (${list.size}): [$summary]")
        return ProviderDataStats(totalCreds, totalAuths, firstAuth)
    }
}
