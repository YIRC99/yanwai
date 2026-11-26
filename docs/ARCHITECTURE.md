# 言外架构说明

言外是一个运行在 **LSPosed / Xposed** 环境下的 Android 微信聊天助手，由**微信宿主侧（Hook 进程）**与**独立应用侧（言外进程）**两大部分协作组成。

## 模块与包结构

源码位于 `app/src/main/java/dev/jev/wechatmood/`：

| 包 | 文件数 | 核心职责 |
| --- | ---: | --- |
| `xposed` | 1 | Xposed 传统入口（`Entry`），负责微信进程启动挂载与异常隔离 |
| `hook` | 31 | 微信界面适配与宿主交互：消息嗅探（`MessageSniffer`）、可见消息与图片收集（`VisibleConversationLearning` / `MediaImage`）、分析卡片与底部提示（`HostUi` / `BubbleDecorator`）、单条翻译菜单（`MessageIntentMenu`）、「＋」横条与回复抽屉（`ReplyHostUi`）、本地历史读取（`ReplyDatabaseHistory`） |
| `analysis` | 15 | 情绪与意图分析协议、JEV 两轮复核、纯 LLM / 混合意图分析、43 套闲聊分析卡模板与动作库、请求队列调度与取消 |
| `reply` | 32 | 「帮忙回复」与「找话题」协议、流式回复生成、狗头军师关系知识库、角色库与联系人背景管理、口吻学习与试回逻辑、天气上下文 |
| `memory` | 8 | 「用户档案」与会话记忆：按联系人/群聊队列（`ConversationQueue`）、待整理文字与图片私有存储（`MemoryStorage` / `MemoryImages`）、分批整理请求与原话依据校验（`ContactLearning` / `ContactModelRequest`） |
| `voice` | 3 | 微信原生语音转写桥接、转写缓存与进度同步 |
| `core` | 39 | 跨进程设置与数据桥（`SettingsProvider` / `SettingsBridge` / `SettingsTransport` / `ModulePrefs`）、持久化缓存（SQLite 分析缓存、设置快照）、日志脱敏与诊断导出（`MoodLog`） |
| `ui` + `MainActivity.kt` | 17 | 独立应用界面：首页导航、意图分析配置、帮忙回复与角色管理（`ReplyRoleEditorActivity`）、口吻页（`MyVoiceActivity`）、用户档案与待整理明细（`MemoryActivity` / `PendingMessagesDialog`）、更多与诊断 |
| `updates` | 2 | GitHub 正式 Release 匿名版本检查与更新提醒 |

## 进程边界与数据流

1. **微信进程（Hook 侧）**
   - 仅负责读取当前可见消息/本机受限历史、挂载 UI 入口（分析卡/底部提示、「＋」横条、回复抽屉、微信设置入口）与触发请求。
   - 不直接读取应用私有文件，全部配置、分析缓存、角色背景、口吻与待整理消息均通过 **UID 受限的 ContentProvider / 绑定服务桥**（`SettingsProvider` / `SettingsTransport`）异步读写，避免慢 IPC 阻塞微信主线程。
   - 离开聊天、滚动滑出或主动关闭会话开关时，取消信号直接穿透到 OkHttp，释放并发名额并丢弃晚到回调。

2. **言外进程（独立应用侧）**
   - 管理全部模型配置（JEV、分析 LLM、回复 LLM）、角色与背景、通用口吻与按联系人/群聊积累的用户档案。
   - 持有私有持久化存储：
     - 私有 `SharedPreferences`（关闭系统备份，保存 API Key 与配置）；
     - 独立 SQLite 分析缓存（上限 5000 条 / 约 32 MiB LRU，按账号、联系人、消息与模型配置隔离）；
     - 私有目录暂存的待整理聊天原文与图片（关闭「随聊天积累」时清空）。

3. **构建与版本**
   - 版本唯一来源为根目录 `version.properties`，通过 Gradle 生成 `BuildConfig.VERSION_NAME` / `BuildConfig.VERSION_CODE`。
   - Git pre-commit 钩子（`.githooks/pre-commit` → `tools/check-version.ps1`）校验每次本地提交均同步推进版本号。
