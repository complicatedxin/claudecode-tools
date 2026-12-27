# db-access — Claude Code 数据库访问插件

让 code agent 在 vibe coding 时**自主发现 schema、组装 SQL、执行并读取结果**，同时人保留对
「连哪个库、能写不能写」的最终控制。核心前提：**agent 组装的 SQL 一律视为不可信**，
所有语句先过安全护栏（fail-closed：解析失败/无法判定 → 拒绝）。

- 形态：标准 **MCP server**（stdio，其他支持 MCP 的 agent 也能用）+ Claude Code plugin 包装
- 技术：Java 21 构建/运行（自有代码 Java 8 语法级别），官方 MCP Java SDK + JDBC + HikariCP + JSqlParser
- 数据库：**MySQL / PostgreSQL / SQLite / SQL Server**（含同协议家族，见下表）；其他数据库 = 新增 `Dialect` 实现 + JDBC 驱动（见「扩展」）

## 数据库支持矩阵

| type（含别名） | 覆盖家族 | 分页方言 | 备注 |
|---|---|---|---|
| `mysql` / `mariadb` | MySQL、MariaDB、TiDB、OceanBase MySQL 模式、PolarDB-MySQL、Aurora MySQL、GreatSQL、TDSQL 等 | LIMIT | 基准实现 |
| `postgresql` / `postgres` / `pg` | PostgreSQL、Greenplum、CockroachDB、YugabyteDB、openGauss/GaussDB、KingbaseES、Redshift、PolarDB-PG 等（PG 协议系，尽力兼容） | LIMIT | `schema` 缺省 public；`SELECT INTO`（建表）被拦截；支持 ON CONFLICT |
| `sqlite` | SQLite（嵌入式文件库，零基础设施） | LIMIT | 用 `file` 配置（支持 `:memory:`）；池=1（单写锁）；PRAGMA 语句 fail-closed，自省走工具；`sqlite_*` 内部表禁写；INSERT OR REPLACE 拒绝 |
| `sqlserver` / `mssql` | SQL Server、Azure SQL | **TOP / OFFSET-FETCH** | 无 LIMIT 自动 TOP 20；有 ORDER BY 用 OFFSET/FETCH；MySQL 风格 LIMIT 自动转换；OFFSET 无 ORDER BY 拒绝并提示；`sys` 禁写；锁提示（UPDLOCK 等）拒绝；本地实例通常需 `encrypt=false` |

> 家族归并原则：协议/驱动可共用的算一类。PG/MSSQL 的真实连接验证由 CI 承担
> （GitHub Actions 起 postgres:16 / mssql:2022 容器跑完整 E2E）；本地验证 MySQL + SQLite。

## 工具面（6 个 MCP 工具）

| 工具 | 说明 |
|---|---|
| `list_datasources` | 数据源清单 + 读写开关 + 状态（**绝不返回凭证**） |
| `list_tables` | 表清单（名称/类型/注释），不受 read 开关限制 |
| `describe_table` | 列/类型/可空/默认值/键/索引/外键/表注释，不受 read 开关限制 |
| `query` | 只读执行（SELECT/SHOW/EXPLAIN/DESCRIBE）；无 LIMIT 自动追加 `LIMIT 20`（可配）；显式 LIMIT 超上限被钳制 |
| `execute` | **仅 INSERT/UPDATE/DELETE**；每次调用经 Claude Code 确认弹窗向你展示 SQL |
| `execute_batch` | **单事务原子批写**：多条 INSERT/UPDATE/DELETE 逐条预检（任一被拒整批零执行），运行期任一失败全部回滚；一次确认展示全部 SQL；上限 `maxBatchStatements`（默认 50） |

## 安全护栏

- 单语句强制；多语句堆叠、MySQL 可执行注释（`/*!…*/`）拒绝；JDBC `allowMultiQueries=false` 双保险
- UPDATE/DELETE 必须有 WHERE，且拒绝恒真式（`1=1`、`TRUE`、`id=5 OR 1=1` 等，尽力检测）
- DDL/存储过程/权限操作（CREATE/ALTER/DROP/TRUNCATE/GRANT/CALL/LOAD DATA/REPLACE…）一律拒绝，
  错误信息提示 agent 转交用户手动执行
- 系统库禁写：`mysql` / `information_schema` / `performance_schema` / `sys`
- 表级写黑名单 `writeDenyTables`（支持 `*` 通配）；多表 UPDATE/DELETE、子查询涉及的表全部校验
- 行数三层防护：SQL LIMIT 追加/钳制 → JDBC `setMaxRows` → 结果截断标记；单元格超长截断
- 查询超时（默认 30s）+ 连接/socket 超时；`SELECT INTO OUTFILE`、`FOR UPDATE` 拒绝
- 审计日志：所有写操作（放行/拒绝/失败）与查询拒绝，JSON lines 记录

## 构建

需要 **JDK 17+（建议 21）+ Maven 3.6+**。自有代码为 Java 8 语法/API 级别
（animal-sniffer 强制校验）；运行时因官方 MCP SDK 需要 JRE 17+。

```bash
mvn package        # 产物: dist/db-access-claudecode.jar（shaded fat jar，~29MB，含四库驱动）
mvn test           # 98 个单测：四方言护栏矩阵/配置/热重载/轮转/池管理
python scripts/e2e.py   # 真实数据库 E2E（本地 MySQL+SQLite；CI 四库全跑）
```

## 配置

配置文件路径：环境变量 `DB_ACCESS_CONFIG` 指定，缺省 `~/.claudecode-tools/.db-access/config.json`。
参考 [config.example.json](config.example.json)。密码推荐 `${ENV_VAR}` 环境变量引用
（缺失时该数据源标记 misconfigured 并给出清晰错误，不会崩溃）。

```json
{
  "defaults": {
    "defaultQueryLimit": 20,      // SELECT 无显式 LIMIT 时自动追加的行数
    "maxQueryRows": 1000,         // 查询结果行数硬上限（显式 LIMIT 也会被钳制）
    "queryTimeoutSeconds": 30,    // 语句查询超时
    "maxCellContentLength": 2000, // 单元格内容最大字符数，超出截断
    "maxBatchStatements": 50      // execute_batch 单次最大语句数
  },
  "auditLogMaxBytes": 5242880,    // 审计日志轮转阈值（默认 5MB）
  "auditLogBackups": 3,           // 轮转备份份数（audit.log.1..N）
  "datasources": [{
    "name": "dev-mysql", "type": "mysql",
    "host": "127.0.0.1", "port": 3306, "database": "mydb",
    "user": "root", "password": "${MYSQL_DEV_PASSWORD}",
    "read": true,                 // 数据查询开关（schema 工具始终可用），默认 true
    "write": true,                // 写工具开关，默认 true
    "writeDenyTables": ["audit_*"],  // write=true 时的表级写黑名单（* 通配）
    "params": { "useSSL": "false" }  // 额外 JDBC 参数（安全关键参数由服务端强制）
  }, {
    "name": "dev-pg", "type": "postgresql",
    "host": "127.0.0.1", "port": 5432, "database": "app",
    "schema": "public",           // 可选，缺省 public（mssql 缺省 dbo）
    "user": "postgres", "password": "${PG_DEV_PASSWORD}"
  }, {
    "name": "local-lite", "type": "sqlite",
    "file": "D:/data/app.db"      // sqlite 专用：文件路径或 :memory:，免 host/user/password
  }, {
    "name": "dev-mssql", "type": "sqlserver",
    "host": "127.0.0.1", "port": 1433, "database": "app",
    "user": "sa", "password": "${MSSQL_DEV_PASSWORD}",
    "params": { "encrypt": "false", "trustServerCertificate": "true" }
  }]
}
```

- 数据源级可覆盖 `defaults` 中四个行数/超时/截断键
- 顶层可选 `auditLogFile` 覆盖审计日志路径；**缺省写 MCP server 所在目录**
  （即 `dist/audit.log`，运行时按 jar 位置推导）；按大小自动轮转
- 未知配置键会直接报错（防止拼写错误被静默忽略）

**配置热重载**：服务器每 5s 检测配置文件变更并自动重载，**无需重启**。改坏了也不怕：
JSON 语法错/未知键/写了一半 → 保留旧配置继续服务，`list_datasources` 的 `configStatus`
会显示 `parse_error_kept_previous` 及错误详情；文件修好后自动恢复。连接参数变更会重建
对应连接池；读写开关/黑名单/限额变更即时生效。

## 安装到 Claude Code

临时加载（开发调试）：

```bash
claude --plugin-dir .    # 在本插件目录（db-access-plugin）内执行
```

永久安装（monorepo 根目录即 marketplace，见上级目录 README）：

```
claude plugin marketplace add complicatedxin/claudecode-tools
claude plugin install db-access@zincyanide-claudecode-tools
```

稀疏检出（只检出本插件目录）：

```
claude plugin marketplace add complicatedxin/claudecode-tools --sparse db-access-plugin
```

本地 monorepo：在仓库根目录执行 `claude plugin marketplace add ./`。

安装后 `/mcp` 可见 `db-access` 的 6 个工具；skill `db-access` 会指导 agent 正确使用。
其他 MCP 客户端：直接以 stdio 方式启动
`java -Xmx96m -XX:+UseSerialGC -jar dist/db-access-claudecode.jar`。

> 写操作确认：`execute` 带 `destructiveHint=true` 注解，Claude Code 默认每次调用弹窗展示 SQL。
> 请勿将 `execute` 加入免确认 allowlist，否则失去逐次确认保护。

## 扩展其他数据库

1. 实现 `db/Dialect.java`：JDBC URL（强制安全参数）、自省查询、分页改写（`applyLimit`）、
   只读元语句白名单、系统库/表判定、能力开关（事务/池容量/连接只读/raw 只读前缀）
2. `pom.xml` 加对应 JDBC 驱动
3. 在 `db/Dialects.java` 注册（含别名），配置 `type` 使用新值
4. 参照 `scripts/e2e.py` 的 generic_section 补 E2E 段 + CI 种子

SQL 护栏基于 JSqlParser 多方言 AST，数据库无关规则（单语句/WHERE/恒真式/黑名单/fail-closed）
全局共享；方言差异全部收敛在 Dialect。标准 LIMIT 系（MySQL/PG/SQLite）复用 `LimitSupport`。

## 已知边界（MVP）

- 单语句调用独立 autocommit；`execute_batch` 提供单调用内事务，无跨调用事务
- 恒真式检测为尽力而为（简单常量式），复杂恒真式不保证识别——写操作仍有用户确认兜底
- SELECT 中调用的存储函数若有副作用无法静态拦截（数据库账号权限是最终防线，建议最小权限账号）
- SQL Server：UNION 等复杂查询不做自动分页改写（拒绝并提示显式 TOP/OFFSET-FETCH）
- SQLite：PRAGMA 一律 fail-closed（部分 PRAGMA 会写库）；表名含特殊字符时自省工具不支持
- PG 协议系衍生库（CockroachDB/openGauss 等）为尽力兼容，以 CI/实测为准
- 远程 HTTP/SSE 部署、数据脱敏未实现