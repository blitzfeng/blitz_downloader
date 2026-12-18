# AGENTS.md

This file provides guidance to AI coding agents (Antigravity and other LLM assistants) working in this repository.

## Project Guidelines

For the comprehensive architecture guide, code style, database design, API signing, and test instructions, please refer to [CLAUDE.md](file:///D:/workplace/BlitzDownloader/CLAUDE.md).

## 语言

- 与用户交流默认使用简体中文；仅在用户明确要求时切换语言。
- 创建或修改需求、设计、规范、任务清单、说明文档和注释时默认使用简体中文；代码标识符、命令、协议字段及必要技术术语可保持原有语言。

## 全局 UI 设计规则

- 开发新功能或调整现有界面时，必须遵循 Google Material Design 3 和[项目 UI 设计规范](docs/ui-design.md)。新增 UI 使用 Jetpack Compose 和 `BlitzTheme`。按组件类型复用统一的圆角、背景、遮罩、间距和文字样式，禁止在业务页面单独定义同类组件的外观。新增样式或调整统一参数时，同步更新公共主题或组件及规范文档。

## 临时恢复功能

- 新增数据恢复功能时，把恢复专用的界面和状态集中放在恢复组件内。普通浏览、下载及管理页只保留必要的接入点，方便恢复结束后移除入口，并继续使用已恢复的下载记录。

## OpenSpec Workflows

This project follows OpenSpec for spec-driven development.
All OpenSpec workflows and skills are configured in:
- `.agents/workflows/`: Antigravity slash commands (`/opsx-propose`, `/opsx-apply`, `/opsx-continue`, etc.)
- `.agents/skills/`: Skills corresponding to OpenSpec workflows
- `openspec/specs/`: Canonical specifications
- `openspec/changes/`: Active and archived change proposals

### Common OpenSpec Commands
- `openspec doctor`: Verify root and relationship health
- `openspec list` / `openspec list --specs`: List changes and specifications
- `openspec validate --all`: Validate all active changes and specs
- `openspec status --all`: View completion status across active changes
