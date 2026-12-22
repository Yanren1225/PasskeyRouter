# PasskeyRouter

[![Android](https://img.shields.io/badge/Android-13%2B%20(API%2033%2B)-3DDC84?logo=android&logoColor=white)](https://github.com/Yanren1225/PasskeyRouter)
[![LSPosed](https://img.shields.io/badge/LSPosed-API%2093%2B-FF6D00)](https://github.com/LSPosed/LSPosed)
[![Miuix](https://img.shields.io/badge/UI-Miuix%20Compose-2563EB)](https://github.com/compose-miuix-ui/miuix)

一个面向小米 **HyperOS / Android 13+** 的 LSPosed 模块，用于在跨设备 Passkey 认证（caBLEv2 / Hybrid）与系统凭据调用流程中绕过小米自带密码管理与 Google Password Manager 的强制接管，将 Passkey 认证统一路由至**任意自定义密码管理工具**。

## 为什么需要它？

在小米 HyperOS 设备上使用第三方密码管理器（如 Bitwarden、1Password、KeePassDX、Proton Pass 等）进行 Passkey 认证——尤其是电脑端弹出二维码、手机扫码完成跨设备登录（caBLEv2）时，通常会遇到三类阻碍：

1. 小米扫一扫 / 相机识别 `FIDO:/` 二维码后直接跳入小米自带密码流程，而非 GMS 跨设备认证入口；
2. GMS 跨设备认证请求强制要求系统级凭据提供方（`isSystemProviderRequired = true`）或限制 `allowedProviders` 白名单；
3. `system_server` 中的 `CredentialManagerService` 会优先调用 `com.miui.passwords` 与 GMS 的 `PasswordAndPasskeyService`。

**PasskeyRouter** 通过四层 Hook 打通整条链路，并提供原生 HyperOS 风格的设置界面，不再局限于单一密码管理器。

## 功能特性

- **支持任意密码管理工具**：基于 Android Credential Manager（`android.service.credentials.CredentialProviderService`），支持 **Bitwarden**、**Bitwarden Beta**、**1Password**、**KeePassDX**、**Proton Pass**、**Keepass2Android**、**Enpass**、**Dashlane**、**Keeper** 或任意其他密码管理应用。
- **HyperOS 风格设置页**：采用 [Miuix](https://github.com/compose-miuix-ui/miuix) 构建，贴合 HyperOS 视觉规范并自动适配浅色 / 深色模式。
- **自动扫描已安装应用**：自动发现设备中声明了 `CredentialProviderService` 的第三方密码管理器，展示真实应用图标、包名与服务类名，点击即可切换。
- **内置预设与手动配置**：支持从主流密码管理器预设快速选择，也支持手动输入任意包名与服务类名（服务类名留空时自动按包名匹配并动态解析）。
- **配置实时生效**：依托 LSPosed `XSharedPreferences`（`xposedsharedprefs`），首次激活并重启后，后续切换目标密码管理器或开关重定向均**无需重启系统**即可生效。

## 安装与使用

### 1. 前置要求

- 小米 HyperOS / Android 13 及以上设备（`minSdk = 33`）
- 已安装 **LSPosed**（支持 Xposed API 93+ 与 `xposedsharedprefs`）
- 设备已安装目标密码管理工具，并在系统设置中启用其「密码与通行密钥」凭据提供服务

### 2. 安装与激活

1. 安装构建好的 APK（或从 [Releases](https://github.com/Yanren1225/PasskeyRouter/releases) 下载）。
2. 打开 **LSPosed 管理器**，启用 **PasskeyRouter** 并确认已勾选以下推荐作用域：

   | 作用域包名 | 作用说明 |
   | --- | --- |
   | `android` | 提升目标密码管理器为 Primary Provider，并过滤小米密码管理与 GMS GPM |
   | `com.google.android.gms` | 放宽跨设备认证的系统 Provider 限制，将目标服务注入 `allowedProviders` |
   | `com.xiaomi.scanner` | 拦截 `FIDO:/` 扫码意图并路由至 GMS `QRBounceActivity` |
   | `com.android.camera` | 拦截系统相机扫码的 `FIDO:/` 意图并路由至 GMS `QRBounceActivity` |
   | `com.android.credentialmanager` | 适配 HyperOS 凭据选择器：目标密码管理器锁定时自动拉起解锁并把凭据结果回传给系统 |

3. **重启设备**使 `system_server` 及相关进程加载模块。
   > 仅在**首次启用**或**更新模块 APK 版本**时需要重启；之后在设置页中切换目标应用或开关重定向均实时生效，无需重启。
4. 从桌面图标或 LSPosed「模块设置」入口打开 **PasskeyRouter**，确认状态为已激活，选择你的目标密码管理工具即可使用。

## 工作原理

跨设备扫码认证（caBLEv2）依赖蓝牙 BLE 广播与 WebSocket 中继隧道建立通道；模块按用户实时配置在四个进程协同工作：

1. **`android`（`system_server`）**
   - Hook `CredentialProviderInfoFactory.getCredentialProviderServices`：将配置的目标密码管理器设为 Primary Provider 并置顶，剔除 `com.miui.passwords` 与 GMS 的 `PasswordAndPasskeyService`（若目标应用本身即其中之一则保留），同时**保留 GMS RemoteService** 以维持 caBLEv2 跨设备隧道。
   - Hook `CredentialManagerServiceImpl.initiateProviderSessions` / `initiateProviderSessionsWithService`：在会话初始化阶段同步过滤小米密码管理与 GMS GPM。
   - 监听 `GetRequestSession` / `CreateRequestSession` 构造，输出客户端诊断日志。
2. **`com.google.android.gms`**
   - Hook `CredentialOption$Builder.setIsSystemProviderRequired` 与 `setAllowedProviders`，以及 `CredentialManager.getCredential` / `createCredential`，将 `isSystemProviderRequired` 改写为 `false` 并将目标凭据服务 `ComponentName` 注入允许列表。
3. **`com.xiaomi.scanner` & `com.android.camera`**
   - 拦截 `FIDO:/` 与 `fido:` URI 意图，统一改写为 `ACTION_VIEW` 并导向 `com.google.android.gms/.fido.authenticator.ui.QRBounceActivity`，防止进入小米自带密码流程。
4. **`com.android.credentialmanager`**
   - 监听 `CredentialSelectorActivity`。当目标密码管理器处于锁定状态、系统只返回一个 `AuthenticationEntry` 时（HyperOS OS4.0 原生 UI 会把它判为非法状态并立即以 `cancelCode=3` 结束会话），模块使用框架为认证条目准备的 fill-in intent（携带 `BEGIN_GET_CREDENTIAL_REQUEST`）直接拉起该提供方的解锁界面；解锁完成后把 `BEGIN_GET_CREDENTIAL_RESPONSE` 封装为 `UserSelectionDialogResult` 回传 system_server，由系统用解锁后的 Passkey 列表重新拉起选择器。解锁期间同时拦截 `sendCancellationCode` 与选择器的提前 `finish()`。

## 网络与代理注意事项

- 跨设备 Passkey 认证（caBLEv2）需要连接 Google / 浏览器中继隧道（默认常用域名 `cable.ua5v.com`，部分代理分流规则集容易遗漏 `ua5v.com`）。
- 如果扫码后长时间卡在「正在连接设备」，请检查：
  - 代理分流规则已将 `ua5v.com` 和 `cable.auth.com` 纳入代理；
  - `com.google.android.gms` 未被分应用代理绕过；
  - 手机与电脑均已开启蓝牙。

## 编译构建

构建环境要求：**JDK 17**、**Android SDK 37**（`compileSdk = 37`，`minSdk = 33`，`targetSdk = 36`）。

```bash
# 构建 Release APK（已开启 R8 混淆与资源压缩）
./gradlew assembleRelease

# 构建 Debug APK
./gradlew assembleDebug
```

产物输出路径：

- Release：`app/build/outputs/apk/release/app-release.apk`
- Debug：`app/build/outputs/apk/debug/app-debug.apk`

## 自动构建与发布（CI/CD）

仓库已配置 GitHub Actions 工作流（[ci.yml](.github/workflows/ci.yml) 与 [release.yml](.github/workflows/release.yml)）：

- **持续集成（`CI`）**：向 `main` / `master` 分支推送代码、发起 Pull Request 或手动触发时，自动执行 `./gradlew assembleDebug assembleRelease` 验证构建并上传 Debug / Release APK 产物（保留 14 天）。
- **自动发布（`Release`）**：推送 `v*` 标签后自动构建对应版本的 Release APK（`PasskeyRouter-<tag>-release.apk`）与校验文件 `SHA256SUMS.txt`，并创建 GitHub Release（含 `-alpha` / `-beta` / `-rc` 等后缀的标签将自动标记为 Pre-release）；也可通过 `workflow_dispatch` 手动触发试构建或指定标签发布：

  ```bash
  git tag v1.0.0
  git push origin v1.0.0
  ```

- **可选 Release 签名 Secret**：如需使用正式签名证书发布，请在仓库 **Settings → Secrets and variables → Actions** 中配置以下 4 个 Secrets（未配置或配置不全时将自动回退为 Debug 签名，不影响 CI/CD 正常跑通）：

  | Secret 名称 | 说明 |
  | --- | --- |
  | `SIGNING_KEYSTORE_BASE64` | `.jks` / `.keystore` 签名文件经 Base64 编码后的内容（如 `base64 -i release.jks \| tr -d '\n'`） |
  | `SIGNING_KEYSTORE_PASSWORD` | Keystore 密码 |
  | `SIGNING_KEY_ALIAS` | 密钥别名（Alias） |
  | `SIGNING_KEY_PASSWORD` | Key 密码 |

## 日志排查

模块所有日志均带有 `[PasskeyRouter]` 前缀，可通过 LSPosed 日志或 `adb logcat` 排查：

```bash
grep -i "PasskeyRouter" /data/adb/lspd/log/modules_*.log
# 或
adb logcat | grep -i "PasskeyRouter"
```

## 致谢

- [Miuix](https://github.com/compose-miuix-ui/miuix) — HyperOS 风格 Jetpack Compose UI 组件库
- [LSPosed](https://github.com/LSPosed/LSPosed) — 现代 Android ART Hook 框架
