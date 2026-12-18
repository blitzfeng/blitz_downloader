"""只复制合成样例。在临时目录验证单案、整目录和异常输入。"""
from contextlib import redirect_stdout
from io import StringIO
import json
from pathlib import Path
import re
import shutil
import tempfile
import unittest
from verify import verify


class Portability(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.root = Path(scratch.name).resolve()
        self.sample = Path(__file__).resolve().parent / "sample" / "analyses"
        original = next(self.sample.iterdir())
        self.case = shutil.copytree(original,self.root / original.name)
        self.manifest = self.case / "manifest-6.json"

    def change(self, **fields):
        m = json.loads(self.manifest.read_bytes())
        m.update(fields)
        self.manifest.write_text(json.dumps(m),encoding="utf8")

    def test_detached(self):
        whole = shutil.copytree(self.sample,self.root/"whole"/"analyses")
        for folder in (self.case,whole/self.case.name):
            output = StringIO()
            with redirect_stdout(output):
                verify(folder)
            self.assertIn("图0",output.getvalue())
            self.assertIn("R1",output.getvalue())
            self.assertIn("补图",output.getvalue())
            self.assertEqual(2,output.getvalue().count("conversations Agent"))
            self.assertEqual(1,output.getvalue().count("conversations 本地"))
            for f in folder.rglob("*.json"):
                self.assertNotRegex(f.read_text(encoding="utf8"),re.compile(
                    r"api[_-]?key|cookie|authorization|bearer |previous_response_id|resp_|https?://|data:image",re.I))

    def test_escape(self):
        self.change(files=[{"path":"../out.jpg"}])
        with self.assertRaisesRegex(ValueError,"越界"):
            verify(self.case)

    def test_unsupported(self):
        self.change(schemaVersion=2)
        with self.assertRaisesRegex(ValueError,"未知版本"):
            verify(self.case)

    def test_partial(self):
        self.change(status="writing")
        with self.assertRaisesRegex(ValueError,"未完成"):
            verify(self.case)

    def test_missing_and_modified(self):
        file = next((self.case/"images").iterdir())
        file.write_bytes(b"x"*file.stat().st_size)
        with self.assertRaisesRegex(ValueError,"摘要不符"):
            verify(self.case)
        file.unlink()
        with self.assertRaisesRegex(ValueError,"缺失文件"):
            verify(self.case)

    def test_duplicate(self):
        entries = json.loads(self.manifest.read_bytes())["files"]
        self.change(files=entries+entries)
        with self.assertRaisesRegex(ValueError,"重复路径"):
            verify(self.case)


if __name__ == "__main__":
    unittest.main()
