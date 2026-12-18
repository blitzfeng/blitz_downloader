"""仅在临时 SQLite 文件中执行 KSP 生成的迁移，测试备份恢复。"""
from pathlib import Path
import json
import re
import sqlite3
import tempfile

app = Path(__file__).resolve().parents[2] / "app"
schemas = app / "schemas/com.blitz.downloader.data.db.AppDatabase"
source = next((app/"build/generated/ksp/debug").rglob("*AutoMigration_41_42_Impl.java"))
sql = re.findall(r'db.execSQL\("(.+?)"\);', source.read_text(encoding="utf8"))
assert len(sql) == 2

def create(db, v):
    for entry in json.loads((schemas/f"{v}.json").read_text(encoding="utf8"))["database"]["entities"]:
        db.execute(entry["createSql"].replace("${TABLE_NAME}",entry["tableName"]))

def tables(db):
    return {name: list(db.execute(f"pragma table_info(`{name}`)"))
            for name, in db.execute("select name from sqlite_master where type='table'")}

with tempfile.TemporaryDirectory() as temp:
    db = sqlite3.connect(temp+"/isolated.db")
    create(db,41)
    old = tables(db)
    for table, columns in old.items():
        if table.startswith("sqlite_"): continue
        vals = [1 if c[2] == "INTEGER" else "fixture" for c in columns]
        db.execute(f"insert into `{table}` values ({','.join('?'*len(vals))})", vals)
    db.commit()
    copy = sqlite3.connect(":memory:")
    db.backup(copy)
    for q in sql: copy.execute(q)
    expected = sqlite3.connect(":memory:")
    create(expected,42)
    def structure(c):
        return {k: [r[:4]+r[5:] for r in v] for k,v in tables(c).items()}
    assert structure(expected) == structure(copy)
    for table, columns in old.items():
        names = ",".join(f"`{r[1]}`" for r in columns)
        q = f"select {names} from `{table}`"
        assert db.execute(q).fetchall() == copy.execute(q).fetchall(), table
    assert copy.execute("select analysisUuid from video_ai_analysis").fetchone() == (None,)
    assert not copy.execute("select * from diagnostic_correction").fetchall()
    print("PASS",len(old),"tables, including", [k for k in old if "preference" in k])
    dao = (app/"src/main/java/com/blitz/downloader/data/db/VideoAiAnalysisDao.kt").read_text(encoding="utf8")
    reviewed = re.search(r'@Query\("""(SELECT c\.\*.*?)"""\)',dao,re.S)[1]
    def eligible():
        return len(copy.execute(reviewed,{"id":"fixture"}).fetchall())
    copy.execute("update video_ai_analysis set analysisUuid='case-one'")
    for i in range(2):
        copy.execute("insert or replace into diagnostic_correction values ('case-one',1,?,'fixture','manual','[]',1,0)",(str(i),))
    assert copy.execute("select count(*) from diagnostic_correction").fetchone() == (1,)
    assert eligible() == 0
    copy.execute("update video_tag_feedback set kind='MISSED'")
    assert eligible() == 1
    for field, value in [("revoked",1),("learn",0),("tagId",2),("analysisUuid","case-two"),("awemeId","another")]:
        copy.execute("savepoint test")
        copy.execute(f"update diagnostic_correction set {field}=?",(value,))
        assert eligible() == 0
        copy.execute("rollback to test")
        copy.execute("release test")
    assert eligible() == 1
    copy.commit()
    restored = sqlite3.connect(":memory:")
    copy.backup(restored)
    assert len(restored.execute(reviewed,{"id":"fixture"}).fetchall()) == 1
    assert restored.execute("pragma integrity_check").fetchone() == ("ok",)
    print("PASS correction upsert, feedback, revocation, consent, identity, backup")
    db.close()
