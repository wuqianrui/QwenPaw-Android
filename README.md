# QwenPaw Chat Android App

基于 QwenPaw RESTful API 的 Android 原生聊天应用，使用 Kotlin 开发，支持 SSE 流式响应。

当前版本：**v1.7**（versionCode 8）

## 更新要点

### v1.7 · 2026-12-14

- **审批震动再加长到 3.6s，改四连震**：波形 `[0, 720, 240, 720, 240, 720, 240, 720]`，总时长 **3600ms**、有效震动 **2.88s**（v1.6 为 1.53s）。
- **为什么是脉冲串而不是把两段直接拉长**：单段超过 1.5s 后体感上等同「一直嗡嗡响」，既听不出节奏也听不出结束；720ms 单段仍落在被确认有效的 800ms 量级，四拍累计够长，保留了「有事件发生」的节奏感。
- 通道不变：仍为 `AudioAttributes.USAGE_NOTIFICATION`，满振幅 255。

### v1.6 · 2026-12-14

- **审批震动加长**：波形 `[0, 600, 180, 750]`，有效震动 **1.35s**（实测 dumpsys `duration: 1559ms`），替换 v1.5 的 220/320ms 两段。通道仍是 `USAGE_NOTIFICATION`。
- **依据是实测手感**：在会话列表页临时挂「800ms 震 + 200ms 停」连震 60s，用户体感「强烈感受到」；而 220/320ms 在面板上被形容成「没有振动」。所以每段拉到 600/750ms —— 接近被确认有效的 800ms 量级，总时长控制在 1.5s 内不至于像来电。
- 临时测试代码已移除（`SessionListActivity` 零改动），`CurrentVibration: null` 复核通过。

### v1.5 · 2026-12-14

- **修复审批面板不震动（真机实测）**：v1.4 的振动调了、权限也有、系统日志里也是 `finished`，但马达不动。根因是单参 `vibrate(effect)` 被系统按 `USAGE_TOUCH` 处理，而机器上 `haptic_feedback_enabled=0`（触感反馈关闭）、触感通道振幅 `0.0`，于是整条振动被降级到不可感知。
- **改走通知通道**：显式传 `AudioAttributes(USAGE_NOTIFICATION)`，绕开触感门控，照常受「振动强度 / 勿扰」策略约束，语义也符合「审批是通知级提醒」。
- **波形加长**：`[0, 220, 130, 320]` 满振幅两段渐强（697ms），替换原来 90/90/170ms 三段短脉冲——后者在 OPPO 线性马达上会被感知成轻微顿感。
- 实测记录：`usage: NOTIFICATION | audioUsage=USAGE_NOTIFICATION | scale: 1800`，`played: 220ms(1.00) / 130ms(0.00) / 320ms(1.00)`。

### v1.4 · 2026-12-14

- **审批面板加震动提醒**：面板弹出时震一次两短一长（约 0.5s）。审批期间 Agent 是阻塞等着的（300s 到期按超时处理），而面板常常是用户切到别的 App、手机揣兜里时才弹出来，只有视觉提示极易整条过期。
- **权限走启动入口**：`VIBRATE` 是 normal 权限（安装即授予、无运行时弹窗），仍按「检查 + 申请」写在启动入口 `LoginActivity`（`ensureVibratePermission()`），不在对话页临时要权限；`HapticAlert` 每次震动前再兜底判断一次。
- **静音不震**：`ringerMode == SILENT` 时跳过——半夜静音被震醒比错过一条审批更糟；响铃/震动模式正常震。
- **失败不影响面板**：无马达、ROM 限制、权限被 appops 关掉都只是不震，`runCatching` 兜住，面板照常弹出。

> 震动波形取舍、权限放在启动入口的理据、以及同日签名迁移的完整过程见 [2026-12-14 开发记录](docs/dev-record/log-20261214.md)。

### v1.3 · 2026-12-14

- **release 签名接入**：`app/build.gradle.kts` 从 `local.properties` 读取 `STORE_FILE_NAME` / `KEY_ALIAS` / `STORE_PWD` / `KEY_PWD`，`assembleRelease` 产出的 `app-release.apk` 已用正式证书（`CN=Wu`，SHA-256 `07c7a41f…7dc7`）签名，不再是 unsigned。
- **凭据不入库**：keystore 放工程根目录、口令放 `local.properties`，两者都被 `.gitignore` 排除；缺任一项时自动跳过签名（`app-release-unsigned.apk`），不会静默退回 debug 签名。
- **构建注记**：本机 AGP 8.5 + 配置缓存组合下 `assembleRelease` 会先撞 `generateReleaseLintModel` 的配置缓存序列化错误，且该任务的依赖未离线缓存；用 `--no-configuration-cache -x generateReleaseLintModel` 可正常出包。

### v1.2 · 2026-12-07

- **新增审计（审批）面板**：对话进行中轮询 `GET /api/console/push-messages`，一旦 Agent 的工具调用命中 ToolGuard 规则、服务端建了 `PendingApproval`（内存态 300s），App 立即弹出面板，由用户选择 **允许** / **拒绝**，并回填 `POST /api/approval/approve|deny`。
- **面板信息完整**：工具名 + 危险等级徽标（严重/高危/中危/低危/提示）+ 命中的规则（`findings_summary`）+ 本次目标（`tool_params` 原文，等宽字体、点击看全文可复制）+ 剩余时间倒计时（归零自动收起）。
- **只放行本次**：`scope` 固定 `exact`，不提供 `similar`（那等于把该工具的同类命令加入白名单，绕过后续审批）。
- **裁决期间不打扰也不失联**：气泡上方提示语切换为 `🛂 等待你授权「Bash」执行...`；面板不可点外部或返回键关闭，避免误触后 Agent 干等到 300s 超时。
- **面板是整屏模态的**：窗口铺满、根布局是个 `clickable` 的全屏容器，落在卡片外的点击/滑动一律被本窗口吃掉，不会穿透到下面的聊天列表（`AlertDialog` + `WRAP_CONTENT` 窗口做不到这点）。
- **关键执行块不截断**：深色终端块封顶 190dp，内容超出就在块内上下滑动，标题右侧显示 `共 N 行`——审批里被省略号盖掉的往往正是末尾那句危险命令。
- **404/409 一律视为已完成**：pending 只在服务端内存，重复提交同一条 `request_id` 返回 404 而非 409，客户端不重试。

> 详细的接口行为、状态机与验证过程见 [2026-12-07 开发记录](docs/dev-record/log-20261207.md)。

### v1.1 · 2026-12-02

- **修复逐字流式失效**：SSE 解析从「按 `status` 判空过滤」改为「按 `object` 字段分派」。AgentScope Runtime 2.0 的 token 级增量事件 `status` 恒为 `null`，旧逻辑会把全部增量丢弃，导致回答要等整轮跑完才一次性出现。
- **修复思考内容混入回答**：完成事件的 `output[]` 同时含 `reasoning` 与 `message` 两段，提取时按 `type` 过滤，气泡只显示正式回答。
- **新增打字机外壳**：渲染节奏与网络节奏解耦，网络按 250ms 成批到达也能平滑逐字输出。
- **修复气泡错位**：回答气泡上方出现大段空白、可继续下滑、结束后才归位 → 聊天列表改为 `stackFromEnd = true` 并关闭 item 动画。
- **新增等待提示**：首字到达前，在 Agent 气泡上方以打字机轮播 `🫧 思考，请耐心等待......` 等三句提示语，替代原来的转圈。

> 详细的排查过程、真实事件结构与经验教训见 [2026-12-02 开发记录](docs/dev-record/log-20261202.md)。

## 接口文档

[api导航](https://qwenpaw.agentscope.io/docs/api-tutorial)
[AgentScope api 文档](https://docs.agentscope.io/api-reference/agent/list-all-agents)

## capture

| 截图 | 描述 | 截图 | 描述 | 截图 | 描述 |
| --- | --- | --- | --- | --- | --- |
| ![login](docs/assets/capture/login.png) | 登录页面 | ![chat_list](docs/assets/capture/chat_list.png) | 聊天列表 | ![chat](docs/assets/capture/chat.png) | 聊天主页面 |

## 技术栈

- **语言**: Kotlin
- **最低 SDK**: 24 (Android 7.0)
- **目标 SDK**: 34 (Android 14)
- **UI 框架**: Android View System + ViewBinding
- **架构**: MVVM (Model-View-ViewModel)
- **数据库**: Room (Jetpack 组件)
- **网络**: HttpURLConnection + Kotlin Coroutines + Flow
- **构建工具**: Gradle 8.5 + AGP 8.5.0

## 项目架构

```
app/
├── src/main/
│   ├── java/com/qwenpaw/chat/
│   │   ├── data/              # 数据层
│   │   │   └── ChatRepository.kt
│   │   ├── db/               # 数据库层 (Room)
│   │   │   ├── AppDatabase.kt
│   │   │   ├── MessageDao.kt
│   │   │   └── MessageEntity.kt
│   │   ├── model/            # 数据模型
│   │   │   └── ChatModels.kt
│   │   ├── network/          # 网络层
│   │   │   ├── AuthService.kt
│   │   │   └── SSEClient.kt
│   │   ├── ui/               # UI 层
│   │   │   ├── ChatActivity.kt
│   │   │   ├── ChatAdapter.kt
│   │   │   └── LoginActivity.kt
│   │   └── util/             # 工具类
│   │       └── TokenManager.kt
│   └── res/
│       ├── layout/           # 布局文件
│       ├── drawable/         # 图标和形状
│       └── values/           # 资源值
```

## 功能特性

- ✅ 用户登录认证（令牌自动刷新）
- ✅ SSE 流式响应（实时显示 AI 回复）
- ✅ 消息本地持久化存储
- ✅ 多轮对话支持（通过 session_id 维持上下文）
- ✅ 消息时间戳显示
- ✅ 用户可配置服务器地址
- ✅ 错误处理和提示
- ✅ 工具调用审计面板（命中安全规则时由用户 允许 / 拒绝）

## 使用说明

### 环境要求

- Android Studio Hedgehog 或更高版本
- JDK 17 或更高版本
- Android SDK 34

### 构建项目

1. 克隆项目后，用 Android Studio 打开 `paw-app` 目录
2. 等待 Gradle 同步完成
3. 点击 Run 按钮安装到设备

### 打 release 包（需要本机签名材料）

keystore 与口令都不入库，缺了也能编译但只会得到 unsigned 包：

1. 把 keystore 放到工程根目录（默认 `mark.keystore.jks`）
2. 在 `local.properties` 补 4 个键：
   ```properties
   STORE_FILE_NAME=mark.keystore.jks
   KEY_ALIAS=mark
   STORE_PWD=<storePassword>
   KEY_PWD=<keyPassword>
   ```
3. 构建（本机 AGP 8.5 + 配置缓存需绕开 lint 模型任务，见 v1.3 注记）：
   ```bash
   JAVA_HOME=<JDK17> ./gradlew :app:assembleRelease --no-configuration-cache \
       -x generateReleaseLintModel -x lintVitalRelease
   # 产物 app/build/outputs/apk/release/app-release.apk
   ```
4. 校验签名：
   ```bash
   apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
   # 期望 Signer #1 certificate DN: CN=Wu
   ```

> 签名一经正式发布就不能更换：换 key 必须先卸载旧包，而卸载会清掉 `/data/data/com.qwenpaw.chat`（服务器地址等配置都在 `shared_prefs/qwenpaw_prefs.xml`）。

### 首次使用

1. 启动应用后，进入登录页面
2. 填写以下信息：
   - **服务器地址**: QwenPaw 服务地址（如 `http://<服务器IP>:8097`）
   - **用户名**: 你的账号
   - **密码**: 你的密码
3. 点击"登录"按钮
4. 登录成功后自动跳转到聊天页面

### 发送消息

1. 在底部输入框输入消息
2. 点击发送按钮或按回车
3. 等待 AI 回复（支持流式显示）

### 修改服务器

如需更换服务器地址，退出登录后重新登录即可。

## API 对接说明

应用对接 QwenPaw RESTful API，详细文档请参考 [QwenPaw RESTful API 文档](docs/qwenpaw-restfull-api.md)。

### 主要接口

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/auth/login` | POST | 用户登录 |
| `/api/console/chat` | POST | 发送聊天消息 (SSE) |
| `/api/console/push-messages` | GET | 轮询待审批工具调用（审计面板数据源） |
| `/api/approval/approve` | POST | 允许执行（`session_id` 必须是 `root_session_id`） |
| `/api/approval/deny` | POST | 拒绝执行（`reason` 会回传 Agent） |

### 请求认证

- 本地请求：自动跳过认证
- 远程请求：需要 Authorization Bearer Token

## 注意事项

1. 应用使用 HTTP 明文传输，请仅在可信任的网络环境中使用
2. 首次登录后，令牌会本地存储，下次启动自动刷新
3. 聊天记录存储在设备本地数据库中
4. SSE 连接超时设置为 3 分钟，适合 AI 回复场景

## 许可证

MIT License

## 联系方式

如有问题或建议，请提交 Issue。
