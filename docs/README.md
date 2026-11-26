# 言外文档索引

这里汇集了「言外（Yanwai）」的架构、功能说明、运维排查与历史发布记录。

## 项目概览与规范（仓库根目录）

- [README.md](../README.md) — 项目介绍、安装配置、隐私边界与构建命令
- [PRODUCT.md](../PRODUCT.md) — 当前产品定位、完整功能与设计原则
- [DESIGN.md](../DESIGN.md) — 独立应用与微信宿主内 UI/交互规范
- [AGENTS.md](../AGENTS.md) — 本地开发、版本推进与验收规则

## 架构与实现

- [ARCHITECTURE.md](ARCHITECTURE.md) — 包结构、进程边界与核心数据流
- [TECHNICAL.md](TECHNICAL.md) — 情绪分析机制与实现说明
- [BACKGROUND.md](BACKGROUND.md) — 跨进程设置桥接与后台保活说明
- [INLINE_RENDERING_RISK.md](INLINE_RENDERING_RISK.md) — 聊天气泡内绘制的可行性与适配风险
- [REPLY_PLUS_RESEARCH.md](REPLY_PLUS_RESEARCH.md) — 微信「＋」扩展入口接入调研

## 功能说明

- [API_PROVIDERS.md](API_PROVIDERS.md) — 模型渠道选择与 API Key 申请指南
- [REPLY_ASSISTANT.md](REPLY_ASSISTANT.md) — 「帮忙回复」与「找话题」机制及配置
- [MY_VOICE.md](MY_VOICE.md) — 「我的口吻」学习、提示词与试回说明
- [VOICE_SUPPORT.md](VOICE_SUPPORT.md) — 微信原生语音转写与支持范围
- [MANUAL_ANALYSIS.md](MANUAL_ANALYSIS.md) — 单条消息「翻译意图」说明
- [INTENT_FLOATING_WINDOW.md](INTENT_FLOATING_WINDOW.md) — 微信内意图分析提示与悬浮显示
- [ANALYSIS_SOURCES.md](ANALYSIS_SOURCES.md) — 联系人背景与分析来源
- [CHAT_TEMPLATES.md](CHAT_TEMPLATES.md) — JEV 闲聊分析卡与动作库说明
- [JEV_QUALITY.md](JEV_QUALITY.md) — JEV 时间、情绪与意图评估

## 运维、更新与排查

- [DIAGNOSTICS.md](DIAGNOSTICS.md) — 运行日志导出与跨进程设置排查
- [UPDATES.md](UPDATES.md) — 版本维护规范与 GitHub Release 更新提醒

## 历史记录与视觉资产

- [releases/](releases/) — 历史版本更新说明
- [VERIFY.md](VERIFY.md) — 历史版本回归与验收记录
- [design/light-ui/](design/light-ui/) — 浅色界面设计稿
- [images/](images/) — 实机效果截图
- [promo/](promo/) — 历史版本宣传文案与素材
