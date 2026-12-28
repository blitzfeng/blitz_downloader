"""只在临时目录模拟站点变更，不调用真实 nginx 或 systemd。"""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import first_install as deploy


class SiteTest(unittest.TestCase):
    def setUp(self):
        scratch = TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        root = Path(scratch.name)
        self.site = root / "example.test.conf"
        self.before = b"server {\n" + deploy.ANCHOR + b"}\n"
        self.after = self.before.replace(deploy.ANCHOR, deploy.ANCHOR + deploy.INCLUDE)
        self.expected = deploy.sha256(self.before).hexdigest()
        self.site.write_bytes(self.before)
        (root / "before.conf").write_bytes(self.before)
        (root / "after.conf").write_bytes(self.after)
        self.limits = root / "00-blitzwatch-limits.conf"
        self.enter = patch.multiple(deploy, BACKUP=root, LIMITS=self.limits)
        self.enter.start()
        self.addCleanup(self.enter.stop)
        for name in ("check_service", "run", "time"):
            mock = patch.object(deploy, name)
            setattr(self, name, mock.start())
            self.addCleanup(mock.stop)

    def change(self, publish=True):
        deploy.change_route(self.site, self.expected, publish)

    def test_install_then_withdraw(self):
        self.change()
        self.assertEqual(self.after, self.site.read_bytes())
        self.assertTrue(self.limits.is_file())
        self.change(False)
        self.assert_baseline()

    def assert_baseline(self):
        self.assertEqual(self.before, self.site.read_bytes())
        self.assertFalse(self.limits.exists())

    def test_reject_drift_before_publish(self):
        self.site.write_bytes(b"updated")
        with self.assertRaises(SystemExit):
            self.change()
        self.assertEqual(b"updated", self.site.read_bytes())
        self.assertFalse(self.limits.exists())

    def test_syntax_failure_restores_site(self):
        self.run.side_effect = [RuntimeError("syntax"), None, None]
        with self.assertRaises(RuntimeError):
            self.change()
        self.assert_baseline()

    def test_drift_after_publish_preserved(self):
        self.change()
        self.site.write_bytes(b"later")
        with self.assertRaises(SystemExit):
            self.change(False)
        self.assertEqual(b"later", self.site.read_bytes())
        self.assertTrue(self.limits.exists())

    def test_health_check_failure(self):
        self.run.side_effect = [None, None, RuntimeError("health"), None, None]
        with self.assertRaises(RuntimeError):
            self.change()
        self.assert_baseline()
