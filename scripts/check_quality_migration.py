"""Exercise actual migration SQL with SQLite and verify preservation of v1 rows.
This is a SQL regression check, not an Android Room instrumentation test.
"""
from pathlib import Path
import re
import sqlite3

source = Path("app/src/main/java/com/payaq/opengatevpn/data/quality/QualityDb.java").read_text()
sql = re.findall(r'db\.execSQL\("([^"]+)"\)', source)
assert len(sql) == 3
db = sqlite3.connect(":memory:")
db.executescript("""
CREATE TABLE attempts (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, configKey TEXT NOT NULL,
network TEXT NOT NULL, result TEXT NOT NULL, reason TEXT NOT NULL, timeMs INTEGER NOT NULL,
elapsedMs INTEGER NOT NULL);
CREATE INDEX index_attempts_configKey ON attempts(configKey);
CREATE INDEX index_attempts_timeMs ON attempts(timeMs);
CREATE TABLE servers (key TEXT PRIMARY KEY NOT NULL, metadata TEXT NOT NULL, fetchedAt INTEGER NOT NULL);
CREATE TABLE configs (key TEXT PRIMARY KEY NOT NULL, data TEXT NOT NULL);
INSERT INTO attempts VALUES (1,'test-config','WIFI-DUAL','SUCCESS','test',1000,3000);
INSERT INTO servers VALUES ('test-config','{}',2000);
INSERT INTO configs VALUES ('test-config','test-data');
""")
with db:
    for statement in sql:
        db.execute(statement)
assert db.execute("SELECT id,configKey,result,timeMs,elapsedMs,startedAt,attemptId FROM attempts").fetchone() == (1,"test-config","SUCCESS",1000,3000,1000,"")
assert db.execute("SELECT COUNT(*) FROM servers JOIN configs USING(key)").fetchone()[0] == 1
assert len(db.execute("PRAGMA index_list(attempts)").fetchall()) == 2
db.execute("INSERT INTO attempts(configKey,network,result,reason,timeMs,elapsedMs,startedAt,attemptId) VALUES (?,?,?,?,?,?,?,?)", ("test-config","WIFI-DUAL","SESSION_END","test",5000,4000,1000,"attempt-test"))
assert db.execute("SELECT timeMs,startedAt,attemptId FROM attempts WHERE id=2").fetchone() == (5000,1000,"attempt-test")
print("Room v1-to-v2 migration SQL preserves old records and supports new timestamps.")
