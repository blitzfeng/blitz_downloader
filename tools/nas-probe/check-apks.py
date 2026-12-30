"""离线核对家庭 NAS 应用的合并清单、签名和原生库。仅处理本机构建产物。"""
import argparse
from hashlib import sha256
import os
from pathlib import Path
import subprocess
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[2]
APPS = {
    "app": "com.blitz.downloader",
    "watch": "com.blitzfeng.blitzwatch",
    "probe": "com.blitz.downloader.nasprobe",
}
NATIVE = "lib/arm64-v8a/libeasytier_android_jni.so"
LICENSES = ("assets/EasyTier-LGPL.txt", "assets/EasyTier-GPL.txt")


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def check(apk, app, tools, lan_only):
    require(apk.is_file(), f"未找到 {apk}")
    signer = "apksigner.bat" if os.name == "nt" else "apksigner"
    subprocess.run([tools / signer, "verify", apk], check=True)
    aapt = tools / ("aapt.exe" if os.name == "nt" else "aapt")
    info = subprocess.check_output([aapt, "dump", "badging", apk], encoding="utf-8")
    require(f"package: name='{APPS[app]}'" in info, f"{app} 的包名不匹配")
    watch = app == "watch"
    require("-car'" not in info.splitlines()[0], "请使用通用版东看看")
    manifest = subprocess.check_output(
        [aapt, "dump", "xmltree", apk, "AndroidManifest.xml"], encoding="utf-8"
    )
    require("android.permission.BIND_VPN_SERVICE" not in manifest, "不允许注册系统 VPN")
    probe = app == "probe"
    require(not (probe and lan_only), "验证包必须包含原生库")
    require(("com.blitz.downloader.probe.ProbeActivity" in manifest) == probe, "验证入口与变体不符")
    with ZipFile(apk) as z:
        names = z.namelist()
        libs = [name for name in names if name.endswith("/libeasytier_android_jni.so")]
        require(libs == ([] if lan_only else [NATIVE]), f"EasyTier 库清单异常 {libs}")
        for license_file in LICENSES:
            require(names.count(license_file) == (0 if lan_only else 1), f"{license_file} 清单异常")
        # AGP 会压缩 APK 资源路径，通过原始素材内容识别验证视频。
        clip = (ROOT / "app/src/nasProbe/res/raw/probe_motion.mp4").read_bytes()
        has_clip = any(i.filename.endswith(".mp4") and i.file_size == len(clip) and z.read(i) == clip
                       for i in z.infolist())
        require(has_clip == probe, "合成验证素材与变体不符")
        if not lan_only:
            for name in (NATIVE, *LICENSES):
                root = ".nas-watch-native" if watch and name == NATIVE else ".nas-native"
                source = ROOT / root / name.replace("lib/", "jniLibs/", 1)
                require(sha256(z.read(name)).digest() == sha256(source.read_bytes()).digest(),
                        f"APK 内 {name} 与构建前校验过的文件不同")
            require((b"Java_com_blitz_core_nas_LoopbackPolicy_nativeStatus" in z.read(NATIVE)) == watch,
                    "自动检测 JNI 与应用类型不符")
    print(f"{app} {APPS[app]} 通过，{'仅局域网' if lan_only else '包含 ARM64 组网库'}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for app in APPS:
        parser.add_argument(f"--{app}", type=Path, metavar="APK")
    parser.add_argument("--lan-only", action="store_true", help="核对 -PnasNative=false 的构建")
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    default_sdk = Path.home() / ("AppData/Local/Android/Sdk" if os.name == "nt" else "Library/Android/sdk")
    parser.add_argument("--build-tools", type=Path, default=(
        Path(sdk) if sdk else default_sdk
    ) / "build-tools/36.0.0")
    args = parser.parse_args()
    if not any(getattr(args, k) for k in APPS):
        parser.error("请指定待检查的 --app、--watch 或 --probe APK")
    for app in APPS:
        if apk := getattr(args, app):
            check(apk, app, args.build_tools, args.lan_only)


if __name__ == "__main__":
    main()
