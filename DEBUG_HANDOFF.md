# PasskeyRouter — HyperOS OS4.0 Bitwarden 锁定解锁回传调试交接

## 环境信息
- **设备 (`mi18`)**: Xiaomi 18, Android 17 (SDK 37), HyperOS OS4.0
- **GMS**: `26.49.34`
- **Bitwarden**: `com.x8bit.bitwarden` `2026.11.1`（自建后端 NodeWarden）
- **系统凭据 UI**: `/product/app/MiuiCredentialManager/MiuiCredentialManager.apk`
- **LSPosed 模块**: `ren.imyan.passkeyrouter`（仓库 `/Users/nihaocun/yanren/miui-passkey-bitwarden-hook`）
- **macOS 构建环境**: 已通过 Homebrew 安装 `openjdk@17` (`17.0.21.1`)
  - 构建命令：`export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home && ./gradlew assembleDebug --no-daemon`
  - 产物路径：`app/build/outputs/apk/debug/app-debug.apk`
- **安装说明**: `mac` 无线调试 `adb connect 192.168.31.53:34927` 会报 `No route to host`，可用局域网临时 HTTP server（`python3 -m http.server <port> --bind 0.0.0.0`）配合 `mi18` 上 `/system/bin/curl` + `pm install -r -d` 安装（已验证与现有安装无签名冲突）。

## 已确认的根因
1. **原始问题（扫码 / Discord App 均提示无 Passkey）**
   - 最初 Discord 的 Passkey 确实不在 Bitwarden 库中（此前网页登录走的是其他提供方）。
   - 重新添加并确认 Bitwarden **解锁后**，Discord Passkey（App 与扫码 caBLEv2）均**正常工作**（`creds=1, auths=0`）。
2. **Bitwarden 锁定时秒关弹窗的根因（HyperOS OS4.0 系统 Bug）**
   - 锁定时 Bitwarden 向系统返回：`creds=0, auths=1`（1 个 `AuthenticationEntry`，Action 为 `com.x8bit.bitwarden.credentials.ACTION_UNLOCK_ACCOUNT`）。
   - `MiuiCredentialManager`（`GetMiCredentialComponentsKt$GetMiCredentialScreen`）只支持 `NOT_APPLICABLE -> PRIMARY_SELECTION` 和 `NOT_APPLICABLE -> REMOTE_ONLY`；即使去掉 `forcePrimary(true)` 或把 `GetModelKt.toGetScreenState` 强改为 `ALL_SIGN_IN_OPTIONS`，仍因 `credentialEntryList` 为空直接触发：
     ```text
     GetMiCredentialScreen: currentScreenState = PRIMARY_SELECTION is illegal, case credentialEntryList is empty
     CredentialSelectorViewModel: UI closed due to illegal internal state
     CredentialManagerRepo: sendCancellationCode cancelCode = 3
     ```
     在 ~19ms 内关闭弹窗。
   - 检查 `MiuiCredentialManager.apk` `classes.dex` 字符串确认：甚至 `UNLOCKED_AUTH_ENTRIES_ONLY` 也直接写了 `UNLOCKED_AUTH_ENTRIES_ONLY is illegal, return`。

## 当前 `MainHook.kt` 已做改动与验证状态
- `hookSystemServer`:
  - 将目标提供方从 `forcePrimary(item, true)` 改为 `forcePrimary(item, false)`（保留 `filtered.add(0, item)` 置顶与剔除 `com.miui.passwords` / GMS `PasswordAndPasskeyService`）。
  - Hook `com.android.server.credentials.ProviderGetSession` 构造函数捕获 `BeginGetCredentialRequest`（**已验证成功捕获**）。
  - Hook `android.credentials.selection.IntentFactory.createCredentialSelectorIntent` / `createCredentialSelectorIntentForCredMan` 与 `com.android.server.credentials.CredentialManagerUi.createPendingIntent` 尝试注入 `BEGIN_GET_CREDENTIAL_REQUEST`（**尚未命中**：`IntentFactory` 这两个方法未触发，`createPendingIntent` 参数里无 `Intent` 对象）。
- `hookCredManUi`:
  - 新增 `logProviderDataList(...)` 打印 `ENABLED` / `DISABLED` provider 的 `creds`、`auths`、`actions`、`remote`。
  - Hook `com.android.credentialmanager.getflow.GetModelKt.toGetScreenState` 将 `auth-only` 场景的 `PRIMARY_SELECTION` 改写为 `ALL_SIGN_IN_OPTIONS`（已命中，但小米 UI 仍会退出）。
  - 检测到 `creds=0 && auths>0` 且 `savedInstanceState == null` 时，从 `AuthenticationEntry.getSlice()` 提取 `SliceItem.FORMAT_ACTION` 的 `PendingIntent`。
  - 使用 `Handler(Looper.getMainLooper()).post { ... }` + `act.startIntentSenderForResult(..., optionsBundle)` 配合 `ActivityOptions.setPendingIntentBackgroundActivityStartMode(1)`：
    - 解决了裸 `PendingIntent.send()` 被 Android BAL 拦截（`result code=102`）的问题；
    - 解决了在 `onCreate` 里同步调用导致的 `5122ms` `APP_SCOUT_HANG` 问题。
  - 拦截 `CredentialManagerRepo.sendCancellationCode` 和 `CredentialSelectorActivity.finish()`（解锁期间防止接结果的 Activity 提前销毁）。
  - 尝试用 `buildUnlockFillInIntent(act.intent)` 传递 `GET_CREDENTIAL_REQUEST` / `BEGIN_GET_CREDENTIAL_REQUEST`。

## 当前剩余问题（交接重点）
解锁后任务栈如下（`CredentialSelectorActivity` 已存活且 `resultTo` 完整）：
```text
Hist #3: com.x8bit.bitwarden/.MainActivity              (resultTo -> CredentialProviderActivity, resultCode=393103817)
Hist #2: com.x8bit.bitwarden/.CredentialProviderActivity (resultTo -> CredentialSelectorActivity, resultCode=20555)
Hist #1: com.android.credentialmanager/.CredentialSelectorActivity
Hist #0: com.discord/.main.MainDefault
```
- **现象**：能自动从 Discord 拉起 Bitwarden 并完成解锁，但解锁后**停留在 Bitwarden `MainActivity`**，没有回传 `RESULT_OK` 给 `CredentialSelectorActivity` / 返回 Discord。
- **已查明线索**：
  1. `com.x8bit.bitwarden` `base.apk` 的 `classes.dex` / `classes2.dex` 中只使用 `android.service.credentials.extra.BEGIN_GET_CREDENTIAL_REQUEST` / `BEGIN_GET_CREDENTIAL_RESPONSE`（以及 `androidx.credentials.provider.extra.EXTRA_BEGIN_GET_CREDENTIAL_OPTION_*`），不读 `GET_CREDENTIAL_REQUEST`。
  2. `RequestInfo` 在 `com.android.credentialmanager` 侧只有 `[getCreateCredentialRequest, getGetCredentialRequest, getRequestToken]`，没有 `getBeginGetCredentialRequest()`。
  3. `system_server` 侧 `ProviderGetSession` 已能捕获 `BeginGetCredentialRequest`，但需要找到真正创建/发送 `CredentialSelectorActivity` Intent 的方法把该 Parcelable 塞进去（反编译 `/system/framework/services.jar` 里 `com.android.server.credentials.CredentialManagerUi.createPendingIntent` 的调用链即可）。
  4. 也可能需要检查 `com.x8bit.bitwarden` 自身的 `CredentialProviderActivity` / `MainActivity` 在 `ACTION_UNLOCK_ACCOUNT` 完成后为何未 `setResult(RESULT_OK); finish()`（必要时把 `com.x8bit.bitwarden` 加入 LSPosed scope 诊断或处理）。

## 建议下一步（给下一个 Agent）
1. 在 `mi18` 上反编译/检查 `services.jar` 中 `CredentialManagerUi.createPendingIntent` 与 `GetRequestSession.launchUiWithProviderData`，确认真正携带 `ENABLED_PROVIDER_DATA_LIST` 的 `Intent` 构造点，注入 `android.service.credentials.extra.BEGIN_GET_CREDENTIAL_REQUEST`。
2. 或直接检查 `com.x8bit.bitwarden` 的 `ACTION_UNLOCK_ACCOUNT` 实现（反编译 `CredentialProviderActivity`），确认它需要的确切 `fillInIntent` extras。
3. 拿到 Bitwarden 解锁后的 `onActivityResult`（`REQ_CODE_AUTO_UNLOCK = 0x504B`）后，确认 `data.extras` 中是否带回 `BEGIN_GET_CREDENTIAL_RESPONSE`：若带回，直接更新/重放给 `CredentialManager` 的 `RESULT_RECEIVER` 或重新发起查询，做到解锁即自动弹出 Passkey 列表，无需切回二次点击。
4. 清理调试过程中已确认无效的冗余 Hook（例如 `GetModelKt.toGetScreenState` 对 HyperOS OS4.0 无效）。
