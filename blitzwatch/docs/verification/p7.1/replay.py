"""从 server/blitzwatch-server 运行。仅使用本机回环身份替身和临时目录。"""
from itertools import combinations
import subprocess
import sys
import unittest

import test_server
from store import now_ms
from model import encode, fresh, merge


def swapped(seq, pair):
    a, b = pair
    items = list(seq)
    items[a], items[b] = items[b], items[a]
    return items


class Acceptance(unittest.TestCase):
    def test_independent_orders(self):
        items = list("ABCDEF")
        relation = fresh()
        def state(seq):
            return dict(name="表", manual=1, members=test_server.members(seq, relation))
        count = 0
        for left in combinations(range(6), 2):
            for right in combinations(sorted(set(range(6)) - set(left)), 2):
                a, b = swapped(items, left), swapped(items, right)
                self.assertEqual(merge(state(items), state(a), state(b)), state(swapped(a, right)))
                count += 1
        self.assertEqual(count, 90)

    def client(self):
        fixture = test_server.Suite()
        self.addCleanup(fixture.doCleanups)
        fixture.setUp()
        return fixture

    def test_rejoin_after_two_restores(self):
        c = self.client()
        c.post(c.create("ABCD"))
        start = c.call("snapshot", who="car")
        self.assertEqual(start["playlists"][0]["deletionEpoch"], 0)
        c.post(c.op("edit", 1, test_server.members("BA", c.rel)))
        c.post(c.op("edit", 1, test_server.members("DC", c.rel, 2)), who="car")
        for version in (3, 5):
            remove = c.op("delete", version)
            self.assertEqual(c.post(remove), c.post(remove))
            c.post(c.op("restore", version + 1, name="重开"))
        current = c.call("snapshot", who="car")
        self.assertEqual(len(current["playlists"]), 1)
        latest = current["playlists"][0]
        self.assertEqual((latest["deletionEpoch"], latest["version"], latest["deletedAt"]), (2, 7, None))
        self.assertEqual([x["videoId"] for x in latest["members"]], list("BADC"))
        after, epochs = start["cursor"], []
        while after < current["cursor"]:
            page = c.page(after, 2, who="car")
            self.assertEqual(page, c.page(after, 2, who="car"))
            self.assertEqual(page["next"], after + 2)
            after = page["next"]
            epochs.extend(x["playlist"]["deletionEpoch"] for x in page["changes"])
        self.assertEqual(epochs, [0, 0, 1, 1, 2, 2])
        self.assertEqual(page["changes"][-1]["playlist"], latest)

    def test_missing_source(self):
        c = self.client()
        c.now = now_ms()
        c.post(c.create())
        config = c.dir/"settings.json"
        config.write_bytes(encode(c.data))
        def export():
            return subprocess.run([sys.executable, "-B", "server.py", str(config), "export"],
                                  capture_output=True, timeout=10)
        self.assertEqual(export().returncode, 0)
        def snapshots():
            return {p: p.read_bytes() for p in c.cfg.root.glob("*/*/*.json")}
        before = snapshots()
        self.assertIn(c.cfg.root/"demo/family/latest.json", before)
        c.cfg.path.rename(c.dir/"原库")
        for empty in (False, True):
            if empty:
                c.cfg.path.touch()
            self.assertNotEqual(export().returncode, 0)
            self.assertEqual(c.cfg.path.exists(), empty)
            if empty:
                self.assertEqual(c.cfg.path.stat().st_size, 0)
            self.assertEqual(snapshots(), before)


if __name__ == "__main__":
    unittest.main()
