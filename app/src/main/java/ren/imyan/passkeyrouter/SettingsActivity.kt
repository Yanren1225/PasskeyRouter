package ren.imyan.passkeyrouter

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Lock
import top.yukonga.miuix.kmp.icon.extended.Refresh
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.RadioButtonLocation
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.utils.overScrollVertical

private const val GITHUB_URL = "https://github.com/Yanren1225/PasskeyRouter"

class SettingsActivity : ComponentActivity() {

    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val prefsHandle = RouterConfig.openPrefs(this)
        val appVersionName = readAppVersionName()

        setContent {
            val themeController = remember { ThemeController(ColorSchemeMode.System) }
            MiuixTheme(controller = themeController) {
                PasskeyRouterSettingsScreen(
                    prefsHandle = prefsHandle,
                    appVersionName = appVersionName,
                    resumeTick = resumeTick,
                    onResolveAppLabel = ::resolveAppLabel,
                    onFindService = { pkg -> ProviderScanner.findServiceForPackage(packageManager, pkg) },
                    onScanProviders = { ProviderScanner.scanInstalledProviders(packageManager) },
                    onOpenUrl = ::openUrl,
                    onShowToast = { msg ->
                        Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
    }

    private fun readAppVersionName(): String {
        return runCatching {
            val flags = PackageManager.PackageInfoFlags.of(0)
            packageManager.getPackageInfo(packageName, flags).versionName?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: "1.0.0"
    }

    private fun resolveAppLabel(pkg: String): String {
        return runCatching {
            val flags = PackageManager.ApplicationInfoFlags.of(0)
            val appInfo = packageManager.getApplicationInfo(pkg, flags)
            appInfo.loadLabel(packageManager).toString().takeIf { it.isNotBlank() }
        }.getOrNull() ?: pkg
    }

    private fun openUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "无法打开链接：$url", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun PasskeyRouterSettingsScreen(
    prefsHandle: RouterConfig.PrefsHandle,
    appVersionName: String,
    resumeTick: Int,
    onResolveAppLabel: (String) -> String,
    onFindService: (String) -> String?,
    onScanProviders: () -> List<InstalledProvider>,
    onOpenUrl: (String) -> Unit,
    onShowToast: (String) -> Unit
) {
    val isModuleActive = prefsHandle.isWorldReadable
    var config by remember { mutableStateOf(RouterConfig.read(prefsHandle.prefs)) }
    var installedProviders by remember { mutableStateOf<List<InstalledProvider>>(emptyList()) }
    var manualRefreshTick by remember { mutableIntStateOf(0) }

    var showCustomDialog by remember { mutableStateOf(false) }
    var showPresetDialog by remember { mutableStateOf(false) }

    LaunchedEffect(resumeTick, manualRefreshTick) {
        config = RouterConfig.read(prefsHandle.prefs)
        installedProviders = withContext(Dispatchers.IO) {
            onScanProviders()
        }
    }

    fun applyTarget(pkg: String, service: String, label: String) {
        RouterConfig.saveTarget(prefsHandle.prefs, pkg, service, label)
        config = config.copy(
            targetPackage = pkg,
            targetService = service,
            targetLabel = label
        )
        onShowToast("已切换至 $label")
    }

    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())

    Scaffold(
        topBar = {
            TopAppBar(
                title = "PasskeyRouter",
                scrollBehavior = scrollBehavior,
                actions = {
                    IconButton(
                        onClick = {
                            manualRefreshTick++
                            onShowToast("已刷新密码管理工具列表")
                        }
                    ) {
                        Icon(
                            imageVector = MiuixIcons.Refresh,
                            contentDescription = "刷新",
                            tint = MiuixTheme.colorScheme.onSurface
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .overScrollVertical()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = innerPadding.calculateBottomPadding() + 24.dp
            )
        ) {
            if (!isModuleActive) {
                item(key = "inactive_warning") {
                    ModuleInactiveWarningCard()
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }

            item(key = "module_status") {
                val serviceDisplay = config.targetService.ifBlank { "（按包名自动匹配服务）" }
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SwitchPreference(
                        checked = config.enabled,
                        onCheckedChange = { enabled ->
                            RouterConfig.saveEnabled(prefsHandle.prefs, enabled)
                            config = config.copy(enabled = enabled)
                        },
                        title = "启用 Passkey 重定向",
                        summary = if (isModuleActive) {
                            "模块已激活 · 配置实时生效"
                        } else {
                            "本地配置模式（需在 LSPosed 中激活）"
                        }
                    )
                    HorizontalDivider()
                    BasicComponent(
                        title = "当前目标",
                        summary = "${config.targetLabel}\n${config.targetPackage}\n$serviceDisplay"
                    )
                }
            }

            item(key = "installed_title") {
                SmallTitle(text = "已安装的密码管理工具")
            }

            item(key = "installed_providers") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    if (installedProviders.isEmpty()) {
                        BasicComponent(
                            title = "未检测到支持的密码管理工具",
                            summary = "请安装支持 Android Passkey（CredentialProviderService）的密码管理器，或使用下方手动配置"
                        )
                    } else {
                        installedProviders.forEachIndexed { index, provider ->
                            if (index > 0) {
                                HorizontalDivider()
                            }
                            val isSelected = config.targetPackage == provider.packageName &&
                                (config.targetService.isBlank() || config.targetService == provider.serviceClassName)
                            val shortService = provider.serviceClassName.substringAfterLast('.')
                            RadioButtonPreference(
                                title = provider.label,
                                summary = "${provider.packageName}\n$shortService",
                                selected = isSelected,
                                startAction = {
                                    ProviderAppIcon(provider = provider)
                                },
                                radioButtonLocation = RadioButtonLocation.End,
                                onClick = {
                                    applyTarget(
                                        pkg = provider.packageName,
                                        service = provider.serviceClassName,
                                        label = provider.label
                                    )
                                }
                            )
                        }
                    }
                }
            }

            item(key = "custom_title") {
                SmallTitle(text = "自定义与预设")
            }

            item(key = "custom_actions") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    ArrowPreference(
                        title = "手动配置目标应用",
                        summary = "自定义任意密码管理器包名与服务类名",
                        onClick = { showCustomDialog = true }
                    )
                    HorizontalDivider()
                    ArrowPreference(
                        title = "从常见密码管理器预设选择",
                        summary = "Bitwarden、1Password、KeePassDX、Proton Pass 等",
                        onClick = { showPresetDialog = true }
                    )
                }
            }

            item(key = "about_title") {
                SmallTitle(text = "关于")
            }

            item(key = "about_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    BasicComponent(
                        title = "版本信息",
                        summary = "PasskeyRouter v$appVersionName"
                    )
                    HorizontalDivider()
                    ArrowPreference(
                        title = "GitHub",
                        summary = GITHUB_URL,
                        onClick = { onOpenUrl(GITHUB_URL) }
                    )
                }
            }
        }

        CustomProviderDialog(
            show = showCustomDialog,
            currentConfig = config,
            onDismiss = { showCustomDialog = false },
            onSave = { pkg, service, label ->
                val resolvedService = service.ifBlank { onFindService(pkg).orEmpty() }
                val resolvedLabel = label.ifBlank { onResolveAppLabel(pkg) }
                applyTarget(pkg, resolvedService, resolvedLabel)
                showCustomDialog = false
            }
        )

        PresetPickerDialog(
            show = showPresetDialog,
            currentPackage = config.targetPackage,
            onDismiss = { showPresetDialog = false },
            onSelectPreset = { preset ->
                val resolvedService = preset.serviceClassName.ifBlank {
                    onFindService(preset.packageName).orEmpty()
                }
                applyTarget(preset.packageName, resolvedService, preset.label)
                showPresetDialog = false
            }
        )
    }
}

@Composable
private fun ModuleInactiveWarningCard() {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MiuixTheme.colorScheme.errorContainer)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = MiuixIcons.Lock,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = "未检测到 LSPosed 激活，请先在 LSPosed 中启用本模块并勾选推荐作用域后重启",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onErrorContainer
            )
        }
    }
}

@Composable
private fun ProviderAppIcon(provider: InstalledProvider) {
    val iconSizePx = with(LocalDensity.current) { 36.dp.roundToPx() }
    val bitmap = remember(provider.packageName, provider.serviceClassName, iconSizePx) {
        provider.icon?.toImageBitmap(iconSizePx)
    }

    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(8.dp))
        )
    } else {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MiuixTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = MiuixIcons.Lock,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun CustomProviderDialog(
    show: Boolean,
    currentConfig: RouterConfig.ConfigSnapshot,
    onDismiss: () -> Unit,
    onSave: (packageName: String, serviceClassName: String, label: String) -> Unit
) {
    var packageInput by remember { mutableStateOf("") }
    var serviceInput by remember { mutableStateOf("") }
    var labelInput by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(show) {
        if (show) {
            packageInput = currentConfig.targetPackage
            serviceInput = currentConfig.targetService
            labelInput = currentConfig.targetLabel
            errorMessage = null
        }
    }

    OverlayDialog(
        show = show,
        title = "手动配置目标应用",
        summary = "服务类名留空时将自动按包名匹配",
        onDismissRequest = onDismiss
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            TextField(
                value = packageInput,
                onValueChange = {
                    packageInput = it
                    if (errorMessage != null) errorMessage = null
                },
                label = "包名（必填，如 com.x8bit.bitwarden）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            TextField(
                value = serviceInput,
                onValueChange = { serviceInput = it },
                label = "服务类名（选填，留空自动匹配）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            TextField(
                value = labelInput,
                onValueChange = { labelInput = it },
                label = "显示名称（选填）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            errorMessage?.let { error ->
                Text(
                    text = error,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TextButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColors()
                )
                TextButton(
                    text = "保存",
                    onClick = {
                        val trimmedPkg = packageInput.trim()
                        if (trimmedPkg.isEmpty()) {
                            errorMessage = "请输入目标应用包名"
                            return@TextButton
                        }
                        onSave(
                            trimmedPkg,
                            serviceInput.trim(),
                            labelInput.trim()
                        )
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary()
                )
            }
        }
    }
}

@Composable
private fun PresetPickerDialog(
    show: Boolean,
    currentPackage: String,
    onDismiss: () -> Unit,
    onSelectPreset: (KnownPreset) -> Unit
) {
    OverlayDialog(
        show = show,
        title = "选择预设密码管理器",
        summary = "若设备已安装对应应用将自动解析其服务类名",
        onDismissRequest = onDismiss
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                ProviderScanner.KNOWN_PRESETS.forEachIndexed { index, preset ->
                    if (index > 0) {
                        HorizontalDivider()
                    }
                    RadioButtonPreference(
                        title = preset.label,
                        summary = preset.packageName,
                        selected = currentPackage == preset.packageName,
                        radioButtonLocation = RadioButtonLocation.End,
                        onClick = { onSelectPreset(preset) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            TextButton(
                text = "关闭",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors()
            )
        }
    }
}

private fun Drawable.toImageBitmap(sizePx: Int): ImageBitmap {
    val targetSize = sizePx.coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    setBounds(0, 0, canvas.width, canvas.height)
    draw(canvas)
    return bitmap.asImageBitmap()
}
