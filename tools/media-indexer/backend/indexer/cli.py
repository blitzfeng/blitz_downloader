import argparse
import json


def main():
    p = argparse.ArgumentParser(description="Blitz 家庭媒体管理")
    p.add_argument(
        "action",
        choices=[
            "bind",
            "bind-shares",
            "inventory",
            "full",
            "incremental",
            "status",
            "pause",
            "resume",
            "cancel",
            "retry",
            "serve",
            "verify",
            "rollback",
            "enable",
            "schedule",
        ],
    )
    p.add_argument("source", nargs="?", choices=["Media", "Collections"])
    p.add_argument("--root")
    p.add_argument("--time")
    p.add_argument("--item")
    p.add_argument("--audience-checked", action="store_true")
    p.add_argument("--atomic-checked", action="store_true")
    p.add_argument(
        "--readonly-share",
        help="已只读挂载的单来源共享根，支持 inventory 与 bind-shares",
    )
    p.add_argument("--index-share", help="直接映射 .blitz 的独立共享")
    args = p.parse_args()
    output = vars(args).pop("index_share")
    share = vars(args).pop("readonly_share")
    from .manager import Manager
    from .volume import Problem

    try:
        if args.action == "bind-shares":
            if not args.source or not share or not output or args.root:
                raise Problem("请指定来源、--readonly-share 和 --index-share")
            print(json.dumps(Manager().bind_shares(args.source, share, output)))
            return 0
        if output is not None:
            raise Problem("仅绑定独立共享时支持 --index-share")
        if share is not None:
            from pathlib import Path

            from .volume import inventory_share

            if args.action != "inventory" or not args.source or args.root or not share:
                raise Problem("只读共享仅支持 inventory Media 或 inventory Collections")
            report = inventory_share(Path(share), args.source)
            print(json.dumps(report, ensure_ascii=False))
            return 0
        if args.action == "serve":
            import uvicorn

            from .api import build

            return uvicorn.run(build(), host="127.0.0.1", port=8731, access_log=False)
        if args.action == "verify":
            from pathlib import Path

            from .publish import verify

            if not args.source:
                raise Problem("请指定来源和卷根")
            result = verify(
                Path(args.root) if args.root else Manager().root(args.source),
                args.source,
            )[1]
        else:
            result = Manager().command(**vars(args))
        print(json.dumps(result, ensure_ascii=False))
        if isinstance(result, dict) and result.get("state") == "失败":
            return 1
    except Exception as e:  # noqa: BLE001 - 在任务边界统一脱敏，避免暴露真实路径和凭据
        print(
            json.dumps(
                {
                    "error": str(e)
                    if isinstance(e, Problem)
                    else "执行失败，请检查依赖、挂载和权限"
                },
                ensure_ascii=False,
            )
        )
        return 1
