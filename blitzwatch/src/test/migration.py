"""在仓库根目录运行，先用 :blitzwatch:kspDebugKotlin 生成迁移。"""
import json
from pathlib import Path
import re
import sqlite3
from tempfile import TemporaryDirectory

root = Path("blitzwatch")
schemas = next((root / "schemas").glob("*.WatchDatabase"))
generated = root / "build/generated/ksp/debug/java"


def populate(db, version, include_pending=True):
    schema = json.loads((schemas / f"{version}.json").read_text())["database"]
    for table in schema["entities"]:
        for item in [table, *table["indices"]]:
            db.execute(item["createSql"].replace("${TABLE_NAME}", table["tableName"]))
    db.execute("INSERT INTO libraries VALUES('old',17,'v17','digest',520,789,'localhost',7,'demo',1,1,1,1,2)")
    db.execute("INSERT INTO authors VALUES('old','a','作者')")
    db.execute("INSERT INTO videos VALUES('old','001','a','样片',NULL,1200,1,12,1,1,1,1)")
    db.execute("INSERT INTO media_assets VALUES('old','001','video','clip.mp4','video',456)")
    if version >= 2:
        db.execute("INSERT INTO watched_videos VALUES('old','001')")
    if version >= 3:
        db.execute("INSERT INTO play_history VALUES(1,'old','001',100,8000)")
        db.execute("""INSERT INTO playback_progress(localId,purpose,roundId,source,shuffled,videoId,
            sha256,size,ordinal,total,pass,positionMs,intent,updatedMs)
            VALUES('old','recent','r','作者',0,'001','video',456,0,1,2,8000,'PAUSED',100)""")
        db.execute("INSERT INTO playback_queue_items VALUES('old','recent',0,'001','001')")
    if version >= 4 and include_pending:
        db.execute("INSERT INTO playlists VALUES('old','p','列表',1,1,'列表',1,NULL,0,1,1,1)")
        db.execute("INSERT INTO playlist_items VALUES('old','p','001','op',0)")
        db.execute("INSERT INTO sync_operations VALUES(1,'op','old','p',NULL,'create','列表',1,1)")
        db.execute("INSERT INTO sync_arguments VALUES('op','001','op',0)")
    return [(t["tableName"], ",".join(f["columnName"] for f in t["fields"])) for t in schema["entities"]]


for start in range(1, 9):
    with TemporaryDirectory() as directory:
        path = Path(directory) / "test.db"
        db = sqlite3.connect(path)
        db.execute("PRAGMA foreign_keys=ON")
        tables = populate(db, start)
        snapshot = {f"SELECT {cols} FROM {name}": db.execute(f"SELECT {cols} FROM {name}").fetchall()
                    for name, cols in tables}
        for i in range(start, 9):
            source = next(generated.rglob(f"WatchDatabase_AutoMigration_{i}_{i+1}_Impl.java")).read_text()
            sql = re.findall(r'db.execSQL\("(.*?)"\);', source)
            assert sql
            if i in (6, 7):
                db.commit()
                db.execute("BEGIN")
                db.execute(sql[0])
                try:
                    db.execute("INSERT INTO libraries SELECT * FROM libraries")
                except sqlite3.IntegrityError:
                    db.rollback()
                else:
                    raise AssertionError("应当回滚")
                db.close()
                db = sqlite3.connect(path)
                db.execute("PRAGMA foreign_keys=ON")
                for query, rows in snapshot.items():
                    assert rows == db.execute(query).fetchall()
                added = "SyncPosition" if i == 6 else "quick_targets"
                assert not db.execute("SELECT name FROM sqlite_master WHERE name=?", (added,)).fetchall()
            for query in sql:
                db.execute(query)
            db.commit()
            db.close()
            db = sqlite3.connect(path)
            db.execute("PRAGMA foreign_keys=ON")
            assert not db.execute("PRAGMA foreign_key_check").fetchall()
            for query, rows in snapshot.items():
                assert rows == db.execute(query).fetchall()
        for table in ("offline_files", "download_tasks", "offline_exclusions", "quick_targets"):
            assert not db.execute(f"SELECT * FROM {table}").fetchall()
        assert db.execute("SELECT homeOrder FROM videos").fetchall() == [(None,)]
        db.close()
        print(f"v{start} → v9 逐版重开通过")

# 使用 Room 实际生成的成员查询检查跨重开行为。SQL 参数和字段随 DAO 变更同步检查。
dao = next(generated.rglob("OfflineDao_Impl.java")).read_text()
queries = ["".join(json.loads(part) for part in re.findall(r'"[^"]*"', expr))
           for expr in re.findall(r'final String _sql = (.*?);', dao, re.S)]
sources = next(q for q in queries if q.startswith("SELECT DISTINCT i.videoId"))
requested = next(q for q in queries if q.startswith("SELECT EXISTS(SELECT DISTINCT i.videoId"))
with TemporaryDirectory() as directory:
    path = Path(directory) / "offline.db"
    db = sqlite3.connect(path)
    db.execute("PRAGMA foreign_keys=ON")
    populate(db, 8, include_pending=False)

    def member(playlist):
        db.execute("INSERT INTO playlists VALUES('old',?,?,1,1,?,1,NULL,0,NULL,0,1)", [playlist] * 3)
        db.execute("INSERT INTO playlist_items VALUES('old',?,'001','op',0)", [playlist])

    def check(wanted):
        assert db.execute(sources, ["old"]).fetchall() == ([("001",)] if wanted else [])
        assert bool(db.execute(requested, ["old", "001"]).fetchone()[0]) == wanted
        assert not db.execute(requested, ["old", "1"]).fetchone()[0]
        assert not db.execute(requested, ["other", "001"]).fetchone()[0]

    member("甲")
    member("乙")
    check(True)
    db.execute("UPDATE playlist_items SET ordinal=NULL WHERE playlistId='甲'")
    check(True)
    db.execute("UPDATE playlists SET activeName=NULL,autoOffline=0 WHERE playlistId='乙'")
    check(False)
    db.execute("UPDATE playlists SET activeName=name WHERE playlistId='乙'")
    check(False)
    db.execute("UPDATE playlist_items SET ordinal=0 WHERE playlistId='甲'")
    check(True)
    db.execute("INSERT INTO offline_exclusions VALUES('old','001')")
    db.executemany("""INSERT INTO download_tasks(manual,token,status,written,localId,videoId,role,path,sha256,size)
        VALUES(1,?,?,100,'old',?,'video','clip.mp4','digest',456)""",
                   [("a", "PAUSED", "001"), ("b", "WAITING", "002")])
    db.commit()
    db.close()
    db = sqlite3.connect(path)
    check(False)
    member("丙")
    check(False)
    assert db.execute("SELECT videoId,status,written FROM download_tasks ORDER BY videoId").fetchall() == [
        ("001", "PAUSED", 100), ("002", "WAITING", 100)]
    db.execute("DELETE FROM offline_exclusions WHERE localId='old' AND videoId='001'")
    check(True)
    db.execute("UPDATE videos SET available=0")
    check(False)
    assert not db.execute("SELECT * FROM sync_operations").fetchall()
    db.close()
    print("成员去重、删除恢复、撤销、重开排除与断点状态通过")
