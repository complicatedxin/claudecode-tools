# claudecode-tools

[![CI](https://github.com/complicatedxin/claudecode-tools/actions/workflows/ci.yml/badge.svg)](https://github.com/complicatedxin/claudecode-tools/actions/workflows/ci.yml)

Claude Code 插件 / skill 组件的 **monorepo**，仓库根即 marketplace（市场名：`zincyanide-claudecode-tools`）。
每个子目录是一个独立插件，可整仓安装，也可用**稀疏检出**只取所需工具。

## 内容

| 目录 | 说明 |
|---|---|
| [`db-access-plugin/`](db-access-plugin/) | 数据库访问 MCP 工具（**MySQL / PostgreSQL / SQLite / SQL Server** 及同协议家族）：schema 自省、只读查询（自动行数上限）、需用户逐次确认的写入（仅 INSERT/UPDATE/DELETE，含原子批写 execute_batch）、配置热重载、SQL 安全护栏与审计轮转。详见其 [README](db-access-plugin/README.md) |

## 安装

前提：Claude Code。`db-access` 另需 PATH 上有 `java`（JRE 17+），并自建
`~/.claudecode-tools/.db-access/config.json`（参照插件内 `config.example.json`，配置自己的数据库与凭证；
**凭证配置永远在仓库外，不随插件分发**）。

**方式一：整仓 marketplace**

```shell
claude plugin marketplace add complicatedxin/claudecode-tools
claude plugin install db-access@zincyanide-claudecode-tools
```

**方式二：稀疏检出**（monorepo 插件多时，只检出需要的目录；github/git 源专用）

```shell
claude plugin marketplace add complicatedxin/claudecode-tools --sparse db-access-plugin
claude plugin install db-access@zincyanide-claudecode-tools
```

**方式三：`git-subdir` 源**（在另一个精选 marketplace 中引用本仓库的某个插件，单独稀疏拉取）

```json
{
  "name": "db-access",
  "source": "git-subdir",
  "url": "complicatedxin/claudecode-tools",
  "path": "db-access-plugin"
}
```

版本锁定：源后加 `#tag`，如 `complicatedxin/claudecode-tools#v0.1.0`。
会话内等价命令：`/plugin marketplace add complicatedxin/claudecode-tools` → `/plugin install db-access@zincyanide-claudecode-tools`。

本地开发调试：

```shell
# 在本仓库根目录执行：
claude --plugin-dir ./db-access-plugin    # 临时加载单个插件
claude plugin marketplace add ./          # 本地 monorepo 作为市场
```

## 新增插件 / skill 组件

1. 根下新建目录（如 `my-plugin/`），放 `.claude-plugin/plugin.json`（name/version/description）；
   按需添加 `.mcp.json`（MCP server）、`skills/<name>/SKILL.md`、`commands/`、`agents/`、`hooks/hooks.json`
2. 在根 `.claude-plugin/marketplace.json` 的 `plugins` 数组注册：
   `{ "name": "my-plugin", "source": "./my-plugin", "description": "…" }`
3. **纯 skill 包**就是只含 `skills/` 的插件目录，同样注册即可
4. 运行期产物（jar 等）**必须提交进仓库**——插件安装没有构建步骤；日志/临时文件已被根 `.gitignore` 忽略
5. 校验：`claude plugin validate my-plugin`

## 开发与 CI

- `db-access-plugin/scripts/`：E2E 脚本与种子 SQL（`python3 scripts/e2e.py`，需本地 MySQL 与
  `DB_ACCESS_CONFIG` 指向的测试配置；单测 `mvn test`）
- GitHub Actions（`.github/workflows/ci.yml`）：push/PR 自动跑 98 单测 + **四库真实 E2E**
  （mysql:8 / postgres:16 / mssql:2022 service 容器 + 嵌入式 SQLite）；
  打 `v*` tag 自动建 Release 并附最新构建的 jar

## 安全约定

- 真实凭证配置位于仓库外（`~/.claudecode-tools/.db-access/` 等），绝不提交
- `target/`、`*.log` 全局忽略（含审计日志）；示例配置只含占位符