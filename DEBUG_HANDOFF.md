# PasskeyRouter — HyperOS OS4.0 Bitwarden 锁定解锁回传（已解决）

> 2026-12-23 真机验证通过：Discord 触发 Passkey → Bitwarden 锁定时自动打开解锁 → 解锁后系统选择器自动弹出 1 个 Passkey → 点选后 Discord 完成登录。

## 测试环境
- **设备**: Xiaomi 18 (`M261DB` / `c3d33696`), Android 17 (SDK 37), HyperOS OS4.0
- **Bitwarden**: `com.x8bit.bitwarden` `2026.11.1`（自建后端 NodeWarden），凭据服务 `com.x8bit.bitwarden.Autofill.CredentialProviderService`
- **系统凭据 UI**: `com.android.credentialmanager` `4.0.6`（`MiuiCredentialManager.apk`）
- **LSPosed 作用域**: `system`、`com.google.android.gms`、`com.xiaomi.scanner`、`com.android.camera`、`com.android.credentialmanager`

## 根因（两层）

1. **解锁后 Bitwarden 没有可回传的请求**
   - `ProviderGetSession` 在构造 `AuthenticationEntry` 时会把原始 `BeginGetCredentialRequest` 放进该条目的 `frameworkExtrasIntent`（key: `android.service.credentials.extra.BEGIN_GET_CREDENTIAL_REQUEST`），系统 UI 启动提供方 PendingIntent 时应把它作为 fill-in intent 一起传入。
   - 旧实现从 `RequestInfo` 自造 fill-in intent，只塞了 `GET_CREDENTIAL_REQUEST`（键不对，且没有 `BEGIN_GET_CREDENTIAL_REQUEST`）。Bitwarden `CredentialProviderActivity` 收到 `ACTION_UNLOCK_ACCOUNT` 后无法记录待处理的查询请求，解锁后自然停在 `MainActivity`。
   - 正确取值：`AuthenticationEntry.getFrameworkExtrasIntent()`。

2. **会话在解锁前就被小米 UI 取消**
   - HyperOS OS4.0 的 `CredentialSelectorActivity` 把只有 `AuthenticationEntry`（`creds=0, auths=1`）判为非法状态：
     `Illegal uiState ... PRIMARY_SELECTION credentialEntryList is empty` → `onInternalError()` →
     `CredentialManagerRepo.Companion.sendCancellationCode(3, ...)`，system_server 的 `GetRequestSession` 立即以取消结束。
   - `sendCancellationCode` 定义在 Kotlin 伴生对象 **`CredentialManagerRepo$Companion`** 上，而不是 `CredentialManagerRepo`。旧代码 hook 的是后者的方法（数量为 0），所以实际从未拦住取消。
   - 单纯把 `toGetScreenState` 改成 `ALL_SIGN_IN_OPTIONS` 也不行，因为 `GetMiCredentialScreen` 的 `NOT_APPLICABLE` 分支只接受 `REMOTE_ONLY` 与 `PRIMARY_SELECTION`。

## 修复（`app/src/main/java/ren/imyan/passkeyrouter/MainHook.kt`）

- `hookCredManUi`：
  - `logProviderDataList` 解析 `GetCredentialProviderData.getProviderFlattenedComponentName()` 与 `AuthenticationEntry` 的 `getKey()` / `getSubkey()` / `getFrameworkExtrasIntent()`，同时从 Slice 取出 `AuthenticationAction` 的 `PendingIntent`。
  - 锁定的 auth-only 场景下，直接用 `AuthenticationEntry` 的原始 `frameworkExtrasIntent` 作为 `startIntentSenderForResult` 的 fill-in intent，不再自造。
  - 同时 hook `CredentialManagerRepo$Companion.sendCancellationCode` 与 `Activity.finish()`，解锁期间拦截小米 UI 的 `cancelCode=3` 和提前关闭；超时放宽到 5 分钟。
  - `onActivityResult(REQ_CODE_AUTO_UNLOCK)` 中拿到 `BEGIN_GET_CREDENTIAL_RESPONSE` 后，按框架协议构造 `ProviderPendingIntentResponse` + `UserSelectionDialogResult`，调用 `UserSelectionDialogResult.addToBundle` 后通过选择器 Intent 里的 `RESULT_RECEIVER.send(2, bundle)` 回传 system_server（与小米 `CredentialManagerRepo.onOptionSelected` 等价，包含 `FINAL_RESPONSE_RECEIVER`（如有）），随后结束旧选择器。旧选择器销毁前继续拦截取消。
- 删除了无效的 `toGetScreenState` 改写与 system_server 侧从未命中的 `IntentFactory` / `CredentialManagerUi.createPendingIntent` / `ProviderGetSession` 捕获 Hook。
- 保留 `CredentialProviderInfoFactory` / `CredentialManagerServiceImpl` 的提供方过滤和目标置顶逻辑、GMS 权限放宽、扫码/相机 FIDO 拦截及请求会话日志。

## 真机验证日志（LSPosed 模块日志 + logcat）

```text
00:12:05.267 CredMan UI ENABLED providers: Bitwarden(creds=0, auths=1)
00:12:05.267 CredMan UI scheduling locked provider unlock: ... fillIn=[...BEGIN_GET_CREDENTIAL_REQUEST]
00:12:05.278 Suppressing CredentialManagerRepo$Companion.sendCancellationCode(3) while unlock is in flight
00:12:05.294 unlock startIntentSenderForResult() succeeded
00:12:07.489 onActivityResult: resultCode=-1, dataKeys=[...BEGIN_GET_CREDENTIAL_RESPONSE]
00:12:07.490 forwardUnlockResult: provider=...Bitwarden entryKey=authentication_action_key subkey=c6f5...
00:12:07.490 (system) onUiEntrySelected with entryType: authentication_action_key
00:12:07.490 (system) Additional content received - removing authentication entry
00:12:07.490 (system) Status changed ... CREDENTIALS_RECEIVED, and source: AUTH_ENTRY
00:12:07.545 CredMan UI ENABLED providers: Bitwarden(creds=1, auths=0)
00:12:10.090 (system) onUiEntrySelected with entryType: credential_key
00:12:10.090 (system) onFinalResponseReceived from: ...Bitwarden
00:12:10.090 (system) finishing session with propagateCancellation false
```

## 本机调试备注
- Windows 构建（沙箱内需要可写的 Gradle/Android 目录）：
  ```powershell
  $env:GRADLE_USER_HOME="$env:TEMP\pkr_gradle_home"
  $env:ANDROID_HOME="C:\Users\yanren\sdk\android"
  $env:ANDROID_USER_HOME="$env:TEMP\pkr_android_home"   # 里面放一份 debug.keystore
  .\gradlew.bat assembleDebug --no-daemon "-Pkotlin.compiler.execution.strategy=in-process"
  ```
- 调试期间曾直接覆盖设备上旧模块的 `base.apk` 并删除 oat 缓存；重启后系统因签名不一致清理了该包。现已用本机 debug 签名（SHA-256 `67bb15f5…9856`）**重新安装**模块，并恢复了 LSPosed 的 enabled 状态与上述 5 个作用域。之后用同一签名 `adb install -r` 即可升级。
- 小米 HyperOS 上 `adb shell input tap` 会被 `INJECT_EVENTS` 权限拒绝，调试时用 `adb shell su -c "input tap x y"` 可以注入。
