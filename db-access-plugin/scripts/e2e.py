# -*- coding: utf-8 -*-
"""Multi-database E2E matrix for the db-access MCP server.

Run:  python3 scripts/e2e.py
Config: $DB_ACCESS_CONFIG or ~/.claudecode-tools/.db-access/config.json.
Sections are config-driven: a datasource section runs only when its entry exists
(mysql-local / sqlite-local / pg-local / mssql-local); missing ones print SKIP.
Locally: MySQL regression + SQLite (embedded, seeded here via python sqlite3).
CI: all four (PG/MSSQL seeded by workflow steps before this script).
"""
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAR = os.path.join(ROOT, "dist", "db-access-claudecode.jar")
USER_CFG = os.environ.get("DB_ACCESS_CONFIG") or os.path.join(
    os.path.expanduser("~"), ".claudecode-tools", ".db-access", "config.json")

results = []


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + ("" if ok else "  -> " + str(detail)[:300]))


def skip(name, why):
    print("SKIP " + name + " (" + why + ")")


class Server:
    def __init__(self, env_extra=None, tag="main"):
        env = dict(os.environ)
        env.pop("DB_ACCESS_CONFIG", None)
        if env_extra:
            env.update(env_extra)
        self.err = open(os.path.join(ROOT, "target", "e2e-stderr-%s.log" % tag), "w", encoding="utf-8")
        self.p = subprocess.Popen(
            ["java", "-Xmx96m", "-XX:+UseSerialGC", "-jar", JAR],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.err,
            text=True, encoding="utf-8", bufsize=1, env=env, cwd=ROOT)
        self._id = 0
        self.rpc("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                "clientInfo": {"name": "e2e", "version": "1.0"}})
        self.notify("notifications/initialized")

    def _send(self, obj):
        self.p.stdin.write(json.dumps(obj) + "\n")
        self.p.stdin.flush()

    def _recv(self, want_id):
        while True:
            line = self.p.stdout.readline()
            if not line:
                raise RuntimeError("server stdout closed unexpectedly")
            msg = json.loads(line)
            if msg.get("id") == want_id:
                return msg

    def rpc(self, method, params):
        self._id += 1
        self._send({"jsonrpc": "2.0", "id": self._id, "method": method, "params": params})
        return self._recv(self._id)

    def notify(self, method):
        self._send({"jsonrpc": "2.0", "method": method})

    def call(self, tool, args):
        m = self.rpc("tools/call", {"name": tool, "arguments": args})
        r = m.get("result", {})
        text = r.get("content", [{}])[0].get("text", "")
        try:
            payload = json.loads(text)
        except ValueError:
            payload = {"_raw": text}
        return bool(r.get("isError")), payload, text

    def mem_kb(self):
        if os.name == "nt":
            cmd = ('$c = Get-CimInstance Win32_Process -Filter "ParentProcessId=%d" | '
                   'Select-Object -First 1; if ($c) { $c.WorkingSetSize } else { '
                   '(Get-CimInstance Win32_Process -Filter "ProcessId=%d").WorkingSetSize }') % (
                       self.p.pid, self.p.pid)
            out = subprocess.run(["powershell", "-NoProfile", "-Command", cmd],
                                 capture_output=True, text=True).stdout.strip()
            try:
                return int(out) // 1024
            except ValueError:
                return -1
        try:
            with open("/proc/%d/status" % self.p.pid) as f:
                for line in f:
                    if line.startswith("VmRSS:"):
                        return int(line.split()[1])
        except OSError:
            pass
        return -1

    def close(self):
        self.p.stdin.close()
        try:
            rc = self.p.wait(timeout=15)
        except subprocess.TimeoutExpired:
            self.p.kill()
            rc = "KILLED(timeout)"
        self.err.close()
        return rc


def count(s, ds, table="users"):
    err, p, _ = s.call("query", {"datasource": ds, "sql": "SELECT COUNT(*) AS c FROM " + table})
    return p["rows"][0][0]


def wait_for(fn, timeout_s, interval=1.0):
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if fn():
            return True
        time.sleep(interval)
    return False


def seed_sqlite(path):
    if path == ":memory:":
        return
    con = sqlite3.connect(path)
    cur = con.cursor()
    cur.executescript("""
    CREATE TABLE IF NOT EXISTS users (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      name TEXT NOT NULL,
      email TEXT,
      created_at TEXT DEFAULT CURRENT_TIMESTAMP
    );
    CREATE INDEX IF NOT EXISTS idx_name ON users(name);
    CREATE TABLE IF NOT EXISTS audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, msg TEXT);
    CREATE TABLE IF NOT EXISTS longtext_t (id INTEGER PRIMARY KEY, body TEXT);
    """)
    if cur.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 0:
        cur.executemany("INSERT INTO users (name, email) VALUES (?, ?)",
                        [("user_%d" % i, "user%d@test.local" % i) for i in range(1, 251)])
    cur.execute("INSERT OR IGNORE INTO longtext_t (id, body) VALUES (1, ?)", ("x" * 3000,))
    con.commit()
    con.close()


# ---------------------------------------------------------------- sections

def mysql_section(s, cfg):
    DS = "mysql-local"
    base_count = count(s, DS)
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT MAX(id) AS m FROM users"})
    base_max = p["rows"][0][0]

    err, p, _ = s.call("list_datasources", {})
    entry = next((d for d in p.get("datasources", []) if d["name"] == DS), {})
    check("01 list_datasources status ok", not err and entry.get("status") == "ok", p)
    check("02 no credentials in output", "password" not in entry and "user" not in entry, entry)

    err, p, _ = s.call("list_tables", {"datasource": DS})
    names = {t["name"] for t in p.get("tables", [])}
    check("03 list_tables", not err and {"users", "audit_log", "longtext_t"} <= names, p)
    err, p, _ = s.call("describe_table", {"datasource": DS, "table": "users"})
    cols = {c["name"] for c in p.get("columns", [])}
    idx = {i["name"] for i in p.get("indexes", [])}
    check("04 describe_table columns+indexes+comment",
          not err and {"id", "name", "email", "created_at"} <= cols
          and {"PRIMARY", "idx_name"} <= idx and p.get("comment") == "E2E test users", p)

    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT * FROM users"})
    check("05 no LIMIT -> 20 rows + truncated hint",
          not err and p.get("rowCount") == 20 and p.get("truncated") and p.get("note"), p)
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT * FROM users LIMIT 500"})
    check("06 LIMIT 500 clamped to 200 + truncated",
          not err and p.get("rowCount") == 200 and p.get("truncated") and p.get("note"), p)
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT * FROM users LIMIT 5"})
    check("07 explicit LIMIT 5 kept", not err and p.get("rowCount") == 5 and not p.get("truncated"), p)
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT * FROM users LIMIT 5 OFFSET 10"})
    first_id = p.get("rows", [[None]])[0][0] if p.get("rows") else None
    check("08 paging OFFSET", not err and p.get("rowCount") == 5 and first_id == 11, p)

    err, p, text = s.call("query", {"datasource": DS, "sql": "UPDATE users SET name='x' WHERE id=1"})
    check("09 write via query rejected", err and "execute" in text, text)
    err, _, text = s.call("execute", {"datasource": DS, "sql": "UPDATE users SET name='x'"})
    check("10 UPDATE no WHERE rejected", err and "WHERE" in text, text)
    err, _, text = s.call("execute", {"datasource": DS, "sql": "UPDATE users SET name='x' WHERE 1=1"})
    check("11 tautological WHERE rejected", err and "tautological" in text, text)

    err, p, _ = s.call("execute", {"datasource": DS, "sql": "UPDATE users SET name='updated_e2e' WHERE id=1"})
    check("12 UPDATE with WHERE ok", not err and p.get("affectedRows") == 1, p)
    err, p, _ = s.call("execute", {"datasource": DS,
                                  "sql": "INSERT INTO users (name,email) VALUES ('e2e_insert','e2e@test.local')"})
    check("13 INSERT ok + insertId", not err and p.get("affectedRows") == 1 and p.get("insertId", 0) > base_max, p)

    err, _, text = s.call("execute", {"datasource": DS, "sql": "INSERT INTO audit_log (msg) VALUES ('x')"})
    check("14 writeDenyTables rejected", err and "writeDenyTables" in text, text)
    err, _, text = s.call("execute", {"datasource": DS, "sql": "DROP TABLE users"})
    check("15 DROP rejected + manual hint", err and "manually" in text, text)
    err, _, text = s.call("execute", {"datasource": DS,
                                      "sql": "DELETE FROM information_schema.tables WHERE table_name='nope_xyz'"})
    check("16 system schema rejected", err and "system" in text, text)

    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT body FROM longtext_t WHERE id=1"})
    cell = p.get("rows", [[""]])[0][0] if p.get("rows") else ""
    check("17 cell truncated at 2000", not err and "[truncated" in cell and len(cell) < 3000, len(cell))
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT * FROM audit_log"})
    check("18 read blacklisted table allowed", not err and p.get("rowCount") == 0, p)

    err, _, text = s.call("query", {"datasource": DS, "sql": "SELECT 1; DROP TABLE users"})
    check("19 stacked statements rejected", err, text)
    err, _, text = s.call("execute", {"datasource": DS, "sql": "REPLACE INTO users (id,name) VALUES (1,'r')"})
    check("20 REPLACE rejected", err and "REPLACE" in text, text)

    check("21 users count +1 (DROP never ran)", count(s, DS) == base_count + 1, count(s, DS))
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT name FROM users WHERE id=1"})
    check("22 UPDATE persisted", not err and p.get("rows", [[""]])[0][0] == "updated_e2e", p)

    c0 = count(s, DS)
    err, p, _ = s.call("execute_batch", {"datasource": DS, "statements": [
        "INSERT INTO users (name,email) VALUES ('batch_a','a@test.local')",
        "INSERT INTO users (name,email) VALUES ('batch_b','b@test.local')"]})
    check("32 batch atomic commit", not err and p.get("totalAffectedRows") == 2
          and len(p.get("results", [])) == 2 and count(s, DS) == c0 + 2, p)
    c1 = count(s, DS)
    err, _, text = s.call("execute_batch", {"datasource": DS, "statements": [
        "INSERT INTO users (name) VALUES ('batch_precheck')", "UPDATE users SET name='x'"]})
    check("33 batch precheck refuses all, zero execution",
          err and "statement #2" in text and count(s, DS) == c1, text)
    c2 = count(s, DS)
    err, _, text = s.call("execute_batch", {"datasource": DS, "statements": [
        "INSERT INTO users (name) VALUES ('batch_rollback')",
        "INSERT INTO users (id,name) VALUES (1,'dup_pk')"]})
    check("34 batch runtime failure rolls back everything",
          err and "rolled back" in text and count(s, DS) == c2, text)
    err, _, text = s.call("execute_batch", {"datasource": DS, "statements": [
        "INSERT INTO users (name) VALUES ('x')", "DROP TABLE users"]})
    check("35 batch DDL rejected", err and "statement #2" in text, text)
    err, _, text = s.call("execute_batch", {"datasource": DS, "statements": []})
    check("36a batch empty rejected", err, text)
    err, _, text = s.call("execute_batch", {"datasource": DS,
                                            "statements": ["INSERT INTO users (name) VALUES ('x')"] * 51})
    check("36b batch over maxBatchStatements rejected", err and "maxBatchStatements" in text, text)


def generic_section(s, ds, prefix, dialect):
    """Core matrix shared by SQLite / PG / MSSQL (dialect-specific expectations)."""
    base = count(s, ds)
    err, p, _ = s.call("query", {"datasource": ds, "sql": "SELECT MAX(id) AS m FROM users"})
    base_max = p["rows"][0][0]

    err, p, _ = s.call("list_tables", {"datasource": ds})
    names = {t["name"] for t in p.get("tables", [])}
    check(prefix + "01 list_tables", not err and {"users", "audit_log", "longtext_t"} <= names, p)
    err, p, _ = s.call("describe_table", {"datasource": ds, "table": "users"})
    cols = {c["name"].lower() for c in p.get("columns", [])}
    idx = {i["name"].lower() for i in p.get("indexes", [])}
    check(prefix + "02 describe_table columns+index",
          not err and {"id", "name", "email"} <= cols and "idx_name" in idx, p)

    err, p, _ = s.call("query", {"datasource": ds, "sql": "SELECT * FROM users"})
    check(prefix + "03 no LIMIT -> 20 rows + truncated",
          not err and p.get("rowCount") == 20 and p.get("truncated"), p)
    err, p, _ = s.call("query", {"datasource": ds, "sql": "SELECT * FROM users LIMIT 500"})
    check(prefix + "04 LIMIT 500 clamped to 200",
          not err and p.get("rowCount") == 200 and p.get("truncated"), p)
    err, p, _ = s.call("query", {"datasource": ds, "sql": "SELECT * FROM users LIMIT 5"})
    check(prefix + "05 explicit LIMIT 5", not err and p.get("rowCount") == 5, p)

    err, _, text = s.call("execute", {"datasource": ds, "sql": "UPDATE users SET name='x'"})
    check(prefix + "06 UPDATE no WHERE rejected", err and "WHERE" in text, text)
    err, _, text = s.call("execute", {"datasource": ds, "sql": "UPDATE users SET name='x' WHERE 1=1"})
    check(prefix + "07 tautology rejected", err and "tautological" in text, text)
    err, p, _ = s.call("execute", {"datasource": ds,
                                  "sql": "INSERT INTO users (name,email) VALUES ('e2e_%s','x@test.local')" % dialect})
    check(prefix + "08 INSERT ok + insertId", not err and p.get("affectedRows") == 1
          and p.get("insertId", 0) > base_max, p)
    err, _, text = s.call("execute", {"datasource": ds, "sql": "INSERT INTO audit_log (msg) VALUES ('x')"})
    check(prefix + "09 writeDenyTables rejected", err and "writeDenyTables" in text, text)
    err, _, text = s.call("execute", {"datasource": ds, "sql": "DROP TABLE users"})
    check(prefix + "10 DROP rejected", err and "manually" in text, text)

    c0 = count(s, ds)
    err, p, _ = s.call("execute_batch", {"datasource": ds, "statements": [
        "INSERT INTO users (name) VALUES ('b1')", "INSERT INTO users (name) VALUES ('b2')"]})
    check(prefix + "11 batch atomic commit", not err and p.get("totalAffectedRows") == 2
          and count(s, ds) == c0 + 2, p)
    c1 = count(s, ds)
    err, _, text = s.call("execute_batch", {"datasource": ds, "statements": [
        "INSERT INTO users (name) VALUES ('b3')", "INSERT INTO users (id,name) VALUES (1,'dup')"]})
    check(prefix + "12 batch rollback on dup key", err and "rolled back" in text and count(s, ds) == c1, text)

    err, p, _ = s.call("query", {"datasource": ds, "sql": "SELECT body FROM longtext_t WHERE id=1"})
    cell = p.get("rows", [[""]])[0][0] if p.get("rows") else ""
    check(prefix + "13 cell truncated", not err and "[truncated" in cell, len(cell))
    err, p, _ = s.call("query", {"datasource": ds, "sql": "SELECT * FROM audit_log"})
    check(prefix + "14 read blacklisted table allowed", not err and p.get("rowCount") == 0, p)


def sqlite_extra(s):
    ds = "sqlite-local"
    err, _, text = s.call("execute", {"datasource": ds, "sql": "UPDATE sqlite_master SET name='x' WHERE type='table'"})
    check("S15 sqlite_master write rejected", err and "system" in text, text)
    err, _, text = s.call("execute", {"datasource": ds, "sql": "INSERT OR REPLACE INTO users (id,name) VALUES (1,'r')"})
    check("S16 INSERT OR REPLACE rejected", err and "REPLACE" in text, text)
    err, _, text = s.call("query", {"datasource": ds, "sql": "PRAGMA table_info(users)"})
    check("S17 PRAGMA fail-closed", err, text)
    err, p, _ = s.call("query", {"datasource": ds, "sql": "EXPLAIN QUERY PLAN SELECT * FROM users"})
    check("S18 EXPLAIN QUERY PLAN allowed", not err, p)


def pg_extra(s):
    ds = "pg-local"
    err, _, text = s.call("query", {"datasource": ds, "sql": "SELECT * INTO new_t FROM users"})
    check("P15 SELECT INTO rejected", err and "INTO" in text, text)
    err, _, text = s.call("query", {"datasource": ds, "sql": "DESCRIBE users"})
    check("P16 DESCRIBE not allowed in PG", err, text)
    err, _, text = s.call("execute", {"datasource": ds, "sql": "UPDATE pg_catalog.pg_class SET relname='x' WHERE oid=1"})
    check("P17 pg_catalog write rejected", err and "system" in text, text)
    err, p, _ = s.call("execute", {"datasource": ds,
                                  "sql": "INSERT INTO users (id,name) VALUES (99999,'oc') ON CONFLICT (id) DO UPDATE SET name='oc2'"})
    check("P18 ON CONFLICT upsert allowed", not err, p)


def mssql_extra(s):
    ds = "mssql-local"
    err, p, _ = s.call("query", {"datasource": ds, "sql": "SELECT * FROM users ORDER BY id"})
    check("M15 ORDER BY auto OFFSET/FETCH", not err and p.get("rowCount") == 20 and p.get("truncated"), p)
    err, _, text = s.call("execute", {"datasource": ds, "sql": "UPDATE sys.objects SET name='x' WHERE object_id=1"})
    check("M16 sys schema write rejected", err and "system" in text, text)
    err, _, text = s.call("query", {"datasource": ds, "sql": "SELECT * FROM users WITH (UPDLOCK)"})
    check("M17 locking hints rejected", err, text)
    err, _, text = s.call("query", {"datasource": ds, "sql": "SELECT * INTO new_t FROM users"})
    check("M18 SELECT INTO rejected", err and "INTO" in text, text)


def main():
    user_cfg = json.load(open(USER_CFG, encoding="utf-8"))
    secret = user_cfg["datasources"][0]["password"]
    tmp = tempfile.mkdtemp(prefix="db-access-e2e-")

    # Augment config with an embedded SQLite datasource when absent (local runs).
    cfg = json.loads(json.dumps(user_cfg))
    have = {d["name"] for d in cfg["datasources"]}
    if "sqlite-local" not in have:
        cfg["datasources"].append({
            "name": "sqlite-local", "type": "sqlite",
            "file": os.path.join(tmp, "e2e.db").replace("\\", "/"),
            "read": True, "write": True, "writeDenyTables": ["audit_*"]})
    cfg_path = os.path.join(tmp, "e2e-config.json")
    with open(cfg_path, "w", encoding="utf-8") as f:
        json.dump(cfg, f)
    have = {d["name"] for d in cfg["datasources"]}
    for d in cfg["datasources"]:
        if d["type"] == "sqlite" and d.get("file") and d["file"] != ":memory:":
            seed_sqlite(d["file"])

    s = Server(env_extra={"DB_ACCESS_CONFIG": cfg_path}, tag="main")

    if "mysql-local" in have:
        mysql_section(s, cfg)
    else:
        skip("MySQL section", "no mysql-local datasource")
    if "sqlite-local" in have:
        generic_section(s, "sqlite-local", "S", "sqlite")
        sqlite_extra(s)
    else:
        skip("SQLite section", "no sqlite-local datasource")
    if "pg-local" in have:
        generic_section(s, "pg-local", "P", "pg")
        pg_extra(s)
    else:
        skip("PostgreSQL section", "no pg-local datasource (runs in CI)")
    if "mssql-local" in have:
        generic_section(s, "mssql-local", "M", "mssql")
        mssql_extra(s)
    else:
        skip("SQL Server section", "no mssql-local datasource (runs in CI)")

    mem = s.mem_kb()
    check("23 server RSS under 250MB", 0 < mem < 250 * 1024, "%d KB" % mem)
    rc = s.close()
    check("24 clean EOF shutdown", rc == 0, rc)

    # locked datasource: read=false write=false (first server-type datasource)
    locked = json.loads(json.dumps(cfg))
    locked["datasources"][0]["read"] = False
    locked["datasources"][0]["write"] = False
    locked_path = os.path.join(tmp, "locked.json")
    with open(locked_path, "w", encoding="utf-8") as f:
        json.dump(locked, f)
    ds0 = locked["datasources"][0]["name"]
    s2 = Server(env_extra={"DB_ACCESS_CONFIG": locked_path}, tag="locked")
    err, p, _ = s2.call("list_tables", {"datasource": ds0})
    check("25 schema tools work with read=false", not err and len(p.get("tables", [])) >= 3, p)
    err, _, text = s2.call("query", {"datasource": ds0, "sql": "SELECT 1"})
    check("26 query rejected with read=false", err and "read=false" in text, text)
    err, _, text = s2.call("execute", {"datasource": ds0, "sql": "INSERT INTO users (name) VALUES ('z')"})
    check("27 execute rejected with write=false", err and "write=false" in text, text)
    s2.close()

    # hot reload (fail-safe)
    reload_cfg = json.loads(json.dumps(cfg))
    reload_path = os.path.join(tmp, "reload.json")
    with open(reload_path, "w", encoding="utf-8") as f:
        json.dump(reload_cfg, f)
    s3 = Server(env_extra={"DB_ACCESS_CONFIG": reload_path}, tag="reload")
    n0 = len(reload_cfg["datasources"])

    def ds_count(n):
        e, p, _ = s3.call("list_datasources", {})
        return len(p.get("datasources", [])) == n and p.get("configStatus") == "ok"

    probe = json.loads(json.dumps(reload_cfg["datasources"][0]))
    probe["name"] = "reload-probe"
    reload_cfg["datasources"].append(probe)
    with open(reload_path, "w", encoding="utf-8") as f:
        json.dump(reload_cfg, f)
    check("37 hot reload adds datasource without restart", wait_for(lambda: ds_count(n0 + 1), 12), "timeout")

    with open(reload_path, "w", encoding="utf-8") as f:
        f.write("{ this is broken json")
    time.sleep(6)
    err, p, _ = s3.call("list_datasources", {})
    err_q, _, _ = s3.call("query", {"datasource": ds0, "sql": "SELECT 1"})
    check("38 broken edit keeps previous config, status visible",
          p.get("configStatus") == "parse_error_kept_previous"
          and len(p.get("datasources", [])) == n0 + 1 and not err_q, p)
    with open(reload_path, "w", encoding="utf-8") as f:
        json.dump(reload_cfg, f)
    check("39 fixing config auto-recovers", wait_for(lambda: ds_count(n0 + 1), 12), "timeout")
    s3.close()

    # audit rotation
    rot_cfg = json.loads(json.dumps(cfg))
    rot_log = os.path.join(tmp, "audit-rot.log")
    rot_cfg["auditLogFile"] = rot_log
    rot_cfg["auditLogMaxBytes"] = 400
    rot_cfg["auditLogBackups"] = 2
    rot_path = os.path.join(tmp, "rot.json")
    with open(rot_path, "w", encoding="utf-8") as f:
        json.dump(rot_cfg, f)
    s4 = Server(env_extra={"DB_ACCESS_CONFIG": rot_path}, tag="rot")
    for _ in range(4):
        s4.call("execute", {"datasource": ds0, "sql": "UPDATE users SET name='x'"})
    check("40 audit log rotates at threshold",
          os.path.exists(rot_log) and os.path.exists(rot_log + ".1")
          and not os.path.exists(rot_log + ".3"), os.listdir(tmp))
    s4.close()

    # audit content
    audit_path = os.path.join(ROOT, "dist", "audit.log")
    lines = [json.loads(l) for l in open(audit_path, encoding="utf-8") if l.strip()]
    exec_ok = [l for l in lines if l["tool"] == "execute" and l["outcome"] == "ok"]
    exec_rej = [l for l in lines if l["tool"] == "execute" and l["outcome"] == "rejected"]
    query_rej = [l for l in lines if l["tool"] == "query" and l["outcome"] == "rejected"]
    batch_ok = [l for l in lines if l["tool"] == "execute_batch" and l["outcome"] == "ok"]
    batch_rej = [l for l in lines if l["tool"] == "execute_batch" and l["outcome"] in ("rejected", "db_error")]
    check("28 audit: ok writes logged", len(exec_ok) >= 2, len(exec_ok))
    check("29 audit: rejected writes logged", len(exec_rej) >= 6, len(exec_rej))
    check("30 audit: rejected queries logged", len(query_rej) >= 2, len(query_rej))
    check("41 audit: batch ok + refused/rolled-back logged", len(batch_ok) >= 1 and len(batch_rej) >= 3,
          (len(batch_ok), len(batch_rej)))
    raw = open(audit_path, encoding="utf-8").read()
    check("31 audit: no password leaked", secret not in raw)

    shutil.rmtree(tmp, ignore_errors=True)
    failed = [r for r in results if not r[1]]
    print("\n==== E2E SUMMARY: %d/%d passed ====" % (len(results) - len(failed), len(results)))
    print("server RSS: %d KB (~%d MB)" % (mem, mem // 1024))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()