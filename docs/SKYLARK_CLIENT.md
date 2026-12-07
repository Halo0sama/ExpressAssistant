# 云雀中枢客户端

2026-10-30 实机审查确认，手机安装版已由 Skylark 适配流程加入中枢连接。此次修复将这一现有连接同步回本项目，避免覆盖安装后丢失已有功能。

- `com/halo/skylark/sdk/HubClient.kt` 和 `ProtocolBridge.kt` 来自本地 Skylark 项目的 SDK 源码，保留协议版本1、调用方 UID 校验、签名固定与用户授权连接流程。
- `ExpressHub.kt` 保留快递事件和用户启用的同步命令；原有本地 AI 配置及 `skylark_link` 连接偏好不被清除。
- 已连接中枢时，请求仍按原有中枢路径执行。中枢故障不会静默导出密钥或切换授权；物流详情保留，并给出可重试的预测状态。

DeepSeek 的旧 Flash 名称仍受兼容支持；此次已用手机配置实际调用验证，没有把模型列表中的命名变化直接当成失败原因。公开协议说明见 [DeepSeek 模型文档](https://api-docs.deepseek.com/quick_start/pricing/)。


## 2026-10-30 公共 SDK 更新

SDK 以 Kotlin 源码保存在 `app/src/main/java/com/halo/skylark/sdk/`，Manifest 与 Application 接线必须随常规构建保留。没有新增常驻服务；已连接失败会显示错误，不会静默导出 Key 或改走直连。

结构化提取、预测、后台笔记任务、JSON 通知建议和摘要使用 `HubContextMode.TASK_ONLY`；普通聊天继续按用户授权共享角色和已确认资料。旧中枢不支持该模式时会要求升级，不会提交带共享上下文的替代请求。需要云雀 0.2.2 或更新版本。

`HubException` 包含稳定 `code`、`retryable`、`submission`、脱敏 `diagnostic`，保留本地 cause。`retryable` 只用于用户主动重试；`UNKNOWN` 代表请求可能已处理，不能自动重放。模型和推理策略由中枢统一确定为 `deepseek-flash` / `none`。

在本地 Skylark 项目中运行 `tools/sync_client_sdk.py --repo <ExpressAssistant 路径>` 更新 SDK。详细约定见 Skylark 项目的 `docs/PROTOCOL.md`。


## 2026-10-31：独立配置与跟随云雀（v0.3.0，优先于上文）

连接联动不改变 AI 来源。默认使用原本的本应用配置；“跟随云雀”通过用户同意的 `config.export` 复制供应商、模型、协议和 Key 到此 App 自己的 Keystore 加密存储。AI 请求由本 App 直接访问供应商，不通过中枢 IPC；中枢强停、未运行或卸载后，已有副本仍能使用。原配置不覆盖，切换可恢复。

`enabled()` 只表示联动授权，`followsHub()` 才表示采用同步副本。`syncAiConfig()` 不在 AI 请求路径内执行，同步失败保留有效副本。SDK 的 `responses` / `chatCompletion` 在本应用模式返回 null，让原客户端继续执行；跟随模式在本地完成协议转换和 HTTP。专用音频服务沿用原应用配置。

共享角色和关于我作为经授权的快照保存，TASK_ONLY 不包含它们。复制过的 Key 无法通过撤销联动远程作废；更新配置需再次同步。所有副本只存密文，不写回原 Key 输入框。

当前接口和 CLI / MCP 约定见中枢 `docs/INDEPENDENT_AI_AND_EXTERNAL_API.md`。使用 AAR 时须提供 coroutines-android 与 OkHttp；目前各应用已有这些依赖。SDK 源码是常规构建的一部分。
