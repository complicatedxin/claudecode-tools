# -*- coding: utf-8 -*-
"""E2E matrix for the db-access MCP server against a real MySQL.

Run:  python3 scripts/e2e.py
Config: $DB_ACCESS_CONFIG or ~/.claudecode-tools/.db-access/config.json
        (datasource name must be 'mysql-local', database db_access_test seeded
        via scripts/e2e-setup.sql + scripts/e2e-data.sql, maxQueryRows=200).
Cross-platform: Windows (javapath shim child-JVM memory) and Linux (/proc).
"""
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAR = os.path.join(ROOT, "dist", "db-access-claudecode.jar")
CFG_PATH = os.environ.get("DB_ACCESS_CONFIG") or os.path.join(
    os.path.expanduser("~"), ".claudecode-tools", ".db-access", "config.json")
DS = "mysql-local"

results = []


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + ("" if ok else "  -> " + str(detail)[:300]))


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
            msg = json.loads(line)  # non-JSON line would raise = stdout pollution check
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
            # PATH "java" may be the Oracle javapath shim (~7MB) spawning the real
            # JVM as a child — measure the child when present.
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


def count(s):
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT COUNT(*) AS c FROM users"})
    return p["rows"][0][0]


def wait_for(fn, timeout_s, interval=1.0):
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if fn():
            return True
        time.sleep(interval)
    return False


def main():
    cfg = json.load(open(CFG_PATH, encoding="utf-8"))
    secret = cfg["datasources"][0]["password"]
    tmp = tempfile.mkdtemp(prefix="db-access-e2e-")

    s = Server(tag="main")
    base_count = count(s)
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT MAX(id) AS m FROM users"})
    base_max = p["rows"][0][0]

    # 1-2. datasources: ok, no credentials leaked
    err, p, _ = s.call("list_datasources", {})
    entry = p["datasources"][0] if p.get("datasources") else {}
    check("01 list_datasources status ok", not err and entry.get("status") == "ok", p)
    check("02 no credentials in output", "password" not in entry and "user" not in entry, entry)

    # 3-4. schema introspection
    err, p, _ = s.call("list_tables", {"datasource": DS})
    names = {t["name"] for t in p.get("tables", [])}
    check("03 list_tables", not err and {"users", "audit_log", "longtext_t"} <= names, p)
    err, p, _ = s.call("describe_table", {"datasource": DS, "table": "users"})
    cols = {c["name"] for c in p.get("columns", [])}
    idx = {i["name"] for i in p.get("indexes", [])}
    check("04 describe_table columns+indexes+comment",
          not err and {"id", "name", "email", "created_at"} <= cols
          and {"PRIMARY", "idx_name"} <= idx and p.get("comment") == "E2E test users", p)

    # 5-8. LIMIT behavior (maxQueryRows=200)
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

    # 9. write via query rejected
    err, p, text = s.call("query", {"datasource": DS, "sql": "UPDATE users SET name='x' WHERE id=1"})
    check("09 write via query rejected", err and "execute" in text, text)

    # 10-11. WHERE rules
    err, _, text = s.call("execute", {"datasource": DS, "sql": "UPDATE users SET name='x'"})
    check("10 UPDATE no WHERE rejected", err and "WHERE" in text, text)
    err, _, text = s.call("execute", {"datasource": DS, "sql": "UPDATE users SET name='x' WHERE 1=1"})
    check("11 tautological WHERE rejected", err and "tautological" in text, text)

    # 12-13. real writes
    err, p, _ = s.call("execute", {"datasource": DS, "sql": "UPDATE users SET name='updated_e2e' WHERE id=1"})
    check("12 UPDATE with WHERE ok", not err and p.get("affectedRows") == 1, p)
    err, p, _ = s.call("execute", {"datasource": DS,
                                  "sql": "INSERT INTO users (name,email) VALUES ('e2e_insert','e2e@test.local')"})
    check("13 INSERT ok + insertId", not err and p.get("affectedRows") == 1 and p.get("insertId", 0) > base_max, p)

    # 14-16. protected targets
    err, _, text = s.call("execute", {"datasource": DS, "sql": "INSERT INTO audit_log (msg) VALUES ('x')"})
    check("14 writeDenyTables rejected", err and "writeDenyTables" in text, text)
    err, _, text = s.call("execute", {"datasource": DS, "sql": "DROP TABLE users"})
    check("15 DROP rejected + manual hint", err and "manually" in text, text)
    err, _, text = s.call("execute", {"datasource": DS,
                                      "sql": "DELETE FROM information_schema.tables WHERE table_name='nope_xyz'"})
    check("16 system schema rejected", err and "system schema" in text, text)

    # 17-18. truncation + read-on-blacklisted-table
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT body FROM longtext_t WHERE id=1"})
    cell = p.get("rows", [[""]])[0][0] if p.get("rows") else ""
    check("17 cell truncated at 2000", not err and "[truncated" in cell and len(cell) < 3000, len(cell))
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT * FROM audit_log"})
    check("18 read blacklisted table allowed", not err and p.get("rowCount") == 0, p)

    # 19-20. stacking + REPLACE
    err, _, text = s.call("query", {"datasource": DS, "sql": "SELECT 1; DROP TABLE users"})
    check("19 stacked statements rejected", err, text)
    err, _, text = s.call("execute", {"datasource": DS, "sql": "REPLACE INTO users (id,name) VALUES (1,'r')"})
    check("20 REPLACE rejected", err and "REPLACE" in text, text)

    # 21-22. writes persisted
    check("21 users count +1 (DROP never ran)", count(s) == base_count + 1, count(s))
    err, p, _ = s.call("query", {"datasource": DS, "sql": "SELECT name FROM users WHERE id=1"})
    check("22 UPDATE persisted", not err and p.get("rows", [[""]])[0][0] == "updated_e2e", p)

    # ---- v0.2.0: execute_batch -------------------------------------------
    c0 = count(s)
    err, p, _ = s.call("execute_batch", {"datasource": DS, "statements": [
        "INSERT INTO users (name,email) VALUES ('batch_a','a@test.local')",
        "INSERT INTO users (name,email) VALUES ('batch_b','b@test.local')"]})
    check("32 batch atomic commit", not err and p.get("totalAffectedRows") == 2
          and len(p.get("results", [])) == 2 and count(s) == c0 + 2, p)

    c1 = count(s)
    err, _, text = s.call("execute_batch", {"datasource": DS, "statements": [
        "INSERT INTO users (name) VALUES ('batch_precheck')",
        "UPDATE users SET name='x'"]})  # no WHERE -> whole batch refused
    check("33 batch precheck refuses all, zero execution",
          err and "statement #2" in text and count(s) == c1, text)

    c2 = count(s)
    err, _, text = s.call("execute_batch", {"datasource": DS, "statements": [
        "INSERT INTO users (name) VALUES ('batch_rollback')",
        "INSERT INTO users (id,name) VALUES (1,'dup_pk')"]})  # runtime dup key -> rollback
    check("34 batch runtime failure rolls back everything",
          err and "rolled back" in text and count(s) == c2, text)

    err, _, text = s.call("execute_batch", {"datasource": DS, "statements": [
        "INSERT INTO users (name) VALUES ('x')", "DROP TABLE users"]})
    check("35 batch DDL rejected", err and "statement #2" in text, text)

    err, _, text = s.call("execute_batch", {"datasource": DS, "statements": []})
    check("36a batch empty rejected", err, text)
    err, _, text = s.call("execute_batch", {"datasource": DS,
                                            "statements": ["INSERT INTO users (name) VALUES ('x')"] * 51})
    check("36b batch over maxBatchStatements rejected", err and "maxBatchStatements" in text, text)

    # 23-24. memory + clean shutdown (measured after full workload)
    mem = s.mem_kb()
    check("23 server RSS under 250MB", 0 < mem < 250 * 1024, "%d KB" % mem)
    rc = s.close()
    check("24 clean EOF shutdown", rc == 0, rc)

    # ---- locked datasource: read=false write=false ------------------------
    locked = json.loads(json.dumps(cfg))
    locked["datasources"][0]["read"] = False
    locked["datasources"][0]["write"] = False
    locked_path = os.path.join(tmp, "locked.json")
    with open(locked_path, "w", encoding="utf-8") as f:
        json.dump(locked, f)
    s2 = Server(env_extra={"DB_ACCESS_CONFIG": locked_path}, tag="locked")
    err, p, _ = s2.call("list_tables", {"datasource": DS})
    check("25 schema tools work with read=false", not err and len(p.get("tables", [])) >= 3, p)
    err, _, text = s2.call("query", {"datasource": DS, "sql": "SELECT 1"})
    check("26 query rejected with read=false", err and "read=false" in text, text)
    err, _, text = s2.call("execute", {"datasource": DS, "sql": "INSERT INTO users (name) VALUES ('z')"})
    check("27 execute rejected with write=false", err and "write=false" in text, text)
    s2.close()

    # ---- v0.2.0: config hot reload (fail-safe) ----------------------------
    reload_cfg = json.loads(json.dumps(cfg))
    reload_path = os.path.join(tmp, "reload.json")
    with open(reload_path, "w", encoding="utf-8") as f:
        json.dump(reload_cfg, f)
    s3 = Server(env_extra={"DB_ACCESS_CONFIG": reload_path}, tag="reload")

    def ds_count(n):
        e, p, _ = s3.call("list_datasources", {})
        return len(p.get("datasources", [])) == n and p.get("configStatus") == "ok"

    probe = json.loads(json.dumps(cfg["datasources"][0]))
    probe["name"] = "reload-probe"
    reload_cfg["datasources"].append(probe)
    with open(reload_path, "w", encoding="utf-8") as f:
        json.dump(reload_cfg, f)
    check("37 hot reload adds datasource without restart", wait_for(lambda: ds_count(2), 12), "timeout")

    with open(reload_path, "w", encoding="utf-8") as f:
        f.write("{ this is broken json")
    time.sleep(6)
    err, p, _ = s3.call("list_datasources", {})
    err_q, _, _ = s3.call("query", {"datasource": DS, "sql": "SELECT 1"})
    check("38 broken edit keeps previous config, status visible",
          p.get("configStatus") == "parse_error_kept_previous"
          and len(p.get("datasources", [])) == 2 and not err_q, p)

    with open(reload_path, "w", encoding="utf-8") as f:
        json.dump(reload_cfg, f)
    check("39 fixing config auto-recovers", wait_for(lambda: ds_count(2), 12), "timeout")
    s3.close()

    # ---- v0.2.0: audit rotation -------------------------------------------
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
        s4.call("execute", {"datasource": DS, "sql": "UPDATE users SET name='x'"})  # rejected, audited
    check("40 audit log rotates at threshold",
          os.path.exists(rot_log) and os.path.exists(rot_log + ".1")
          and not os.path.exists(rot_log + ".3"), os.listdir(tmp))
    s4.close()

    # ---- audit content checks ---------------------------------------------
    audit_path = os.path.join(ROOT, "dist", "audit.log")
    lines = [json.loads(l) for l in open(audit_path, encoding="utf-8") if l.strip()]
    exec_ok = [l for l in lines if l["tool"] == "execute" and l["outcome"] == "ok"]
    exec_rej = [l for l in lines if l["tool"] == "execute" and l["outcome"] == "rejected"]
    query_rej = [l for l in lines if l["tool"] == "query" and l["outcome"] == "rejected"]
    batch_ok = [l for l in lines if l["tool"] == "execute_batch" and l["outcome"] == "ok"]
    batch_rej = [l for l in lines if l["tool"] == "execute_batch" and l["outcome"] in ("rejected", "db_error")]
    check("28 audit: 2 ok writes logged", len(exec_ok) >= 2, len(exec_ok))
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