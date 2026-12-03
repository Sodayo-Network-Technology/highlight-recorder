# Android 取证客户端 · UAT 构建与安装（R42 更新）

## 构建（在 highlight-recorder 仓库根目录）

环境要求：JDK 17+、Android SDK platform 35 / build-tools 35（`local.properties` 写本机 `sdk.dir`，不入库）。

```bash
# A. 可安装的测试包（debug 签名，仅 UAT；允许隔离栈 http，生产仍走 https）
./gradlew :app:assembleDebug
#   产物：app/build/outputs/apk/debug/app-debug.apk

# B. 交付 Owner 正式签名的未签名包（R42 起，无凭据也能构建）
./gradlew :app:assembleRc
#   产物：app/build/outputs/apk/rc/app-rc-unsigned.apk（未签名）

# C. 若由 Owner 直接出已签名 RC（凭据只经环境注入，绝不入仓）
export RC_KEYSTORE_PATH=/path/to/owner.keystore
export RC_STORE_PASSWORD=<口令>
export RC_KEY_ALIAS=<别名>
export RC_KEY_PASSWORD=<密钥口令，可省略则同 store>
./gradlew :app:assembleRc
#   产物：app/build/outputs/apk/rc/app-rc.apk（已签名）
```

- 密钥必须由 Owner 生成/保管并决定分发方式；仓库内**不含任何签名密钥**；历史泄露密钥已退役（ac22356），禁止复用。
- 未提供 `RC_KEYSTORE_PATH` 时 Gradle 会打印警告并回退为未签名包，不再以 `SigningConfig "rc" is missing required property "storeFile"` 失败。

## 安装与使用（员工日常）

1. 安装 APK → 完成 onboarding 授权（悬浮窗/通知/电池白名单；Android 9 及以下另需存储权限）
2. 设置 → 云端上传：**服务器地址**填正式域名（`https://…`，客户端强制 https+公网）→ 主管在 Drive 网页端发起配对 → 输入 10 位码 → 立即配对
3. 主页「开始循环录制」（每次需系统录屏确认）→ 违规时点悬浮球/通知「保存回放」→ 自动上传（断网自动重试，见「上传队列」）
4. 上传落点由服务端配对响应决定：恰一 editor 岗位时为证据空间 `pending/<本人>`，否则旧 `my/移动端取证`（兼容值，不猜测归属）
5. 上传后到 OA 网页把录像关联到处罚记录（App 不写 OA、设备 Token 仅 ingest 权限）

## 本轮（R42）验证级别与已知边界

- 构建：`assembleDebug` + `assembleRc` 成功；debug 包 `versionCode=11 / versionName=1.2.4`，targetSdk 35、minSdk 26。
- 单测：64 个 JVM 单测全绿（含新增 `SaveSpaceGuardTest` 5 例）。
- 真机：**本轮未重跑真机**；历史 P60（Android 12）A01–A06 通过基于 v1.2.3。本轮新增的存储不足提示、服务重建停止、麦克风缺失降级需真机复核。
- 安装/安装包验证：APK 元数据与权限已用 `aapt dump badging` 核对；未在本机模拟器安装（按 R42 要求不重复录制实验）。

## 验收状态（如实）
- 模拟器历史全链已通（配对 UI→真录制→sdkt_ 上传→OA 关联）
- **正式 HTTPS 域名 + 真机的 App UI 配对验收待做**（协议级验证不替代 App 级验收）
- 正式发布签名属 Owner 决策（需提供 keystore/口令/别名与分发方式）
