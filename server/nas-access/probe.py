"""仅在本机启动三个隔离节点，临时文件与输出均不保留凭据。"""
import asyncio
import json
import secrets
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def main(folder, root):
    cli = folder / "easytier-cli"
    core = folder / "easytier-core"
    rpc = [f"127.0.0.1:{port()}" for _ in range(3)]
    endpoint = f"tcp://127.0.0.1:{port()}"
    net = "isolated-" + secrets.token_hex(8)
    secret = secrets.token_urlsafe(30)
    processes = {}

    def call(i, *args):
        res = subprocess.run([cli, "-p", rpc[i], "-o", "json", *args], timeout=5,
                             capture_output=True)
        if res.returncode:
            return None
        return json.loads(res.stdout)

    def stop(i):
        p = processes.pop(i)
        p.terminate()
        p.wait(5)

    def start(i, key=None):
        file = root / f"{i}.toml"
        if not file.exists():
            content = f'''instance_name = "probe{i}"
ipv4 = "10.237.231.{i+1}/24"
dhcp = false
listeners = {json.dumps([] if i else [endpoint])}
stun_servers = ["127.0.0.1:9"]
tcp_stun_servers = ["127.0.0.1:9"]
'''
            if not i:
                content += f'credential_file = "{root / "creds.json"}"\n'
            content += f'[network_identity]\nnetwork_name = "{net}"\n'
            if not i:
                content += f'network_secret = "{secret}"\n'
            content += '[secure_mode]\nenabled = true\n'
            if i:
                content += f'local_private_key = "{key}"\n[[peer]]\nuri = "{endpoint}"\n'
            content += '''[flags]
no_tun = true
enable_ipv6 = false
disable_upnp = true
disable_udp_hole_punching = true
disable_tcp_hole_punching = true
disable_relay_data = true
private_mode = true
'''
            file.write_text(content)
        processes[i] = subprocess.Popen([core, "-r", rpc[i], "-c", file], cwd=root, stdout=subprocess.DEVNULL,
                                        stderr=subprocess.DEVNULL)
        for _ in range(60):
            time.sleep(.2)
            if processes[i].poll() is not None:
                raise RuntimeError(f"节点 {i} 未能启动")
            if call(i, "peer") is not None:
                return
        raise RuntimeError("管理端口未就绪")

    def peers():
        data = call(0, "peer")
        assert data is not None
        return {i for i in [1, 2] if f"10.237.231.{i+1}" in json.dumps(data)}

    def expect(expected):
        for _ in range(80):
            if peers() == expected:
                print("管理端可见测试客户端", sorted(expected), flush=True)
                return
            time.sleep(.25)
        raise RuntimeError(f"当前可见 {peers()}，预期 {expected}")

    try:
        start(0)
        if "--adapter" in sys.argv:
            from agent import EasyTier
            adapter = EasyTier(cli, rpc[0].split(":")[1])
            value = asyncio.run(adapter.issue("nas-probe",600))
            assert value
            asyncio.run(adapter.revoke("nas-probe"))
            asyncio.run(adapter.revoke("nas-probe"))
            print("管理接口签发与幂等撤销通过")
        for i in [1, 2]:
            doc = call(0, "credential", "generate", "--credential-id", f"probe{i}",
                       "--ttl", "600", "--reusable", "false")
            assert doc is not None
            if isinstance(doc, list):
                doc = doc[0]
            if "credential_secret" not in doc:
                print(list(doc.keys()))
            start(i, doc["credential_secret"])
        expect({1, 2})
        stop(1)
        expect({2})
        start(1)
        expect({1, 2})
        stop(0)
        start(0)
        expect({1, 2})
        assert call(0, "credential", "revoke", "probe1") is not None
        expect({2})
        stop(1)
        start(1)
        for _ in range(20):
            time.sleep(.5)
            assert peers() == {2}
        stop(2)
        start(2)
        expect({2})
        print("撤销后重启验证通过")
    finally:
        for i in list(processes):
            stop(i)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        main(Path(sys.argv[1]).resolve(), Path(tmp))
