---
name: db-access
description: Use when a task needs database schema or data — inspecting tables/columns/indexes, running SELECT queries, or inserting/updating/deleting rows via the db-access MCP tools (list_datasources, list_tables, describe_table, query, execute).
---

# DB Access — guarded database tools

MCP server `db-access` provides five tools. All SQL you assemble is checked by a
safety guard before execution; rejections explain the violated rule.

## Workflow

1. **`list_datasources`** — see configured datasources, their `read`/`write` flags
   and status. Never ask the user for credentials; connections are pre-configured.
2. **`list_tables` / `describe_table`** — learn the real schema (columns, types,
   keys, indexes, foreign keys, comments) BEFORE writing SQL. Do not guess column
   names. These work even when a datasource has `read: false`.
3. **`query`** (reads) — SELECT / SHOW / EXPLAIN / DESCRIBE.
4. **`execute`** (single write) — INSERT / UPDATE / DELETE only. The user must
   confirm every call; the confirmation dialog shows your SQL.
5. **`execute_batch`** (atomic multi-write) — an ordered array of INSERT/UPDATE/
   DELETE statements executed in ONE transaction: all guard-checked up front
   (any rejection refuses the whole batch, nothing executed), any runtime failure
   rolls back everything. Prefer it for related rows (e.g. parent + children).
   One confirmation shows all statements. Max 50 statements (maxBatchStatements).

## Write SQL in the datasource's dialect

`list_datasources` reports each datasource's `type`. Supported: mysql (MariaDB/
TiDB/OceanBase MySQL-mode family), postgresql (PG-wire family), sqlite, sqlserver.

- **SQL Server**: no LIMIT — use `TOP n`, or `ORDER BY ... OFFSET m ROWS FETCH
  NEXT n ROWS ONLY` (ORDER BY is mandatory for OFFSET/FETCH). A MySQL-style
  LIMIT is auto-converted; UNION queries need explicit TOP/OFFSET-FETCH.
- **SQLite**: embedded file DB. PRAGMA statements are refused — use
  list_tables/describe_table for introspection. `EXPLAIN QUERY PLAN` works.
- **PostgreSQL**: mind the `schema` (default public); qualify names when needed.
  `SELECT INTO` creates a table and is refused; `ON CONFLICT DO UPDATE` is fine.
- Auto row-capping applies everywhere (default 20 when no explicit cap).

## Rules the guard enforces (do not fight them)

- A SELECT without explicit `LIMIT` gets `LIMIT 20` appended automatically. For
  more rows use an explicit `LIMIT` (hard-capped at `maxQueryRows`, default 1000);
  page with `LIMIT n OFFSET m`. Check the `truncated` flag in results.
- `UPDATE`/`DELETE` require a real `WHERE`. Missing or tautological (`1=1`,
  `TRUE`, `id=5 OR 1=1`) conditions are rejected.
- Exactly one statement per call; stacked statements and MySQL executable
  comments (`/*! ... */`) are rejected.
- DDL and admin statements (CREATE/ALTER/DROP/TRUNCATE/RENAME/GRANT/CALL/
  LOAD DATA/REPLACE) are **not supported**. When a task needs them: write the SQL
  for the user, explain what it does, and ask the user to run it manually.
- System schemas (`mysql`, `information_schema`, `performance_schema`, `sys`)
  and per-datasource `writeDenyTables` patterns are write-protected.
- `SELECT ... INTO OUTFILE/DUMPFILE` and locking reads (`FOR UPDATE`) are rejected.

## Behavior expectations

- Before calling `execute`, briefly tell the user what the statement changes.
  Keep writes minimal and targeted (specific rows, explicit column lists).
- A rejected statement: read the reason, fix the SQL, retry the FIXED version —
  never retry the same rejected SQL unchanged.
- A database error (unknown column, constraint violation, ...): read the message,
  re-check the schema with `describe_table`, then correct and retry.
- Single writes are autocommit; use `execute_batch` when several writes must
  succeed or fail together. There are no cross-call transactions. Verify results
  with `query` afterwards.
- Datasource config hot-reloads within seconds (no server restart). If a call
  reports a config problem, check `list_datasources` → `configStatus`:
  `parse_error_kept_previous` means the config file was edited into a broken
  state and the previous config is still serving — tell the user to fix the file.
- Long cell values are truncated in results; do not assume a truncated value is
  the full value.