"""通过专用测试模拟器和本机回环验证 Android 端与两个 HTTPS 服务互操作。"""
import asyncio
import base64
import os
import ssl
import subprocess
import unittest
from contextlib import AsyncExitStack

from aiohttp.test_utils import TestServer

import test_gateway


class Android(test_gateway.GatewayTest):
    with_manager = True
    test_limited_network = test_wss_capability = None
    test_lease_expiry = test_sources = test_rollback = test_grants = test_other_installation = test_play = test_webdav = None

    def configure_home(self, cfg):
        from test_playlists import prepare
        cfg["site"] = "https://nas.example.org:5246/"
        prepare(cfg, self.root)

    async def test_android(self):
        # 使用独立网关端口，验证实际路由器部署模式的逻辑 origin 和签名。
        self.cfg["site"] = self.agent.cfg["site"] = "https://nas.example.org:5246/"
        adb = [os.environ.get("ADB", "adb"), "-s", "emulator-5584"]
        async with AsyncExitStack() as stack:
            ports = {}
            for name in ("watch","downloader","home"):
                if name == "home":
                    server = self.home
                else:
                    server = TestServer(self.control.app(),scheme="https")
                    await server.start_server(ssl=self.tls)
                    stack.push_async_callback(server.close)
                port = "tcp:"+str(server.port)
                subprocess.run(adb+["reverse","--no-rebind",port,port],check=True)
                stack.callback(subprocess.run,adb+["reverse","--remove",port])
                ports[name] = str(server.port)
            cert = ssl.PEM_cert_to_DER_cert((self.root/"cert").read_text())
            extra = ["-e","certificate",base64.b64encode(cert).decode()]
            for name,value in ports.items():
                extra.extend(["-e",name,value])
            pkg = "com.blitz.core.nas"
            cmd = adb + ["shell","am","instrument","-w",*extra,"-e","class",
                         pkg+".PersonalAccessTest,"+pkg+".NasVaultTest",
                         pkg+".test/androidx.test.runner.AndroidJUnitRunner"]
            proc = await asyncio.create_subprocess_exec(*cmd,stdout=asyncio.subprocess.PIPE)
            async with asyncio.timeout(90):
                while proc.returncode is None:
                    await self.agent.sync()
                    await asyncio.sleep(.15)
            output = (await proc.stdout.read()).decode()
            print(output)
            self.assertIn("OK (", output)
            self.assertEqual(self.file.read_bytes(),b"synthetic")
            self.assertEqual(len(self.native.active),2)


if __name__ == "__main__":
    unittest.main()
