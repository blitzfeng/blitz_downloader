"""格式 1 的输入约束和三方合并。"""
import hashlib
import json
import re
import unicodedata
import uuid

DAY = 86400000
TTL = 30 * DAY


class Error(Exception):
    def __init__(self, status, code):
        self.status, self.code = status, code


def check(ok, status=400, code="invalid_request"):
    if not ok:
        raise Error(status, code)


def decode(raw):
    def unique(pairs):
        obj = dict(pairs)
        check(len(obj) == len(pairs))
        return obj

    try:
        return json.loads(raw.decode("utf8"), object_pairs_hook=unique,
                          parse_constant=lambda _: check(False))
    except (ValueError, RecursionError):
        raise Error(400, "invalid_request") from None


def encode(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()


def digest(obj):
    return hashlib.sha256(encode(obj)).hexdigest()


def number(n, minimum=0):
    return type(n) is int and minimum <= n < 2**63


def key(s):
    return isinstance(s, str) and re.fullmatch("[A-Za-z0-9_-]{1,80}", s)


def uid(s):
    return isinstance(s, str) and re.fullmatch("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}", s)


def fresh():
    return str(uuid.uuid4())


def label(s):
    return (isinstance(s, str) and s.strip() and "://" not in s
            and all(unicodedata.category(c) not in ("Cc", "Cs") for c in s))


def member(m, nullable=False):
    check(isinstance(m, dict) and m.keys() == {"videoId", "relation", "ordinal"})
    check(label(m["videoId"]) and uid(m["relation"]))
    check(number(m["ordinal"]) or (nullable and m["ordinal"] is None))


def parse(body):
    check(isinstance(body, dict))
    op = {"name": None, "manual": None, **body}
    check(op.keys() == {"generation", "format", "operationId", "playlistId", "baseVersion",
                        "kind", "name", "manual", "arguments"})
    gen = op.pop("generation")
    check(key(gen) and number(op["format"]) and op["format"] == 1)
    check(uid(op["operationId"]) and uid(op["playlistId"]))
    k, args = op["kind"], op["arguments"]
    check(k in ("create", "rename", "order", "append", "edit", "clean", "undo", "delete", "restore"))
    check(op["baseVersion"] is None if k == "create" else number(op["baseVersion"], 1))
    if k in ("create", "rename", "restore"):
        check(label(op["name"]))
        op["name"] = op["name"].strip()
    else:
        check(op["name"] is None)
    check(number(op["manual"]) if k in ("create", "order") else op["manual"] is None)
    check(isinstance(args, list))
    if k != "create":
        check(bool(args) == (k in ("append", "edit", "clean", "undo")))
    for m in args:
        member(m, True)
    args.sort(key=lambda m: m["videoId"])
    check(len({m["videoId"] for m in args}) == len(args))
    return gen, op


def intent(base, op):
    """按共同基础一次性替换所有指定位置，避免交换时覆盖。"""
    k = op["kind"]
    state = dict(base)
    for field in ("name", "manual"):
        if op[field] is not None:
            state[field] = op[field]
    if not op["arguments"]:
        return state
    items = {m["videoId"]: m for m in base["members"]}
    original = list(items)
    for m in op["arguments"]:
        v, rel, pos = m["videoId"], m["relation"], m["ordinal"]
        if v in items:
            check(k in ("edit", "clean", "undo") and rel == items[v]["relation"])
            if pos is None:
                check(k != "undo")
                del items[v]
                continue
        else:
            check(k in ("create", "append", "undo") and rel == op["operationId"] and pos is not None)
        items[v] = m
    ordered = sorted(items.values(), key=lambda m: m["ordinal"])
    check(all(m["ordinal"] == i for i, m in enumerate(ordered)))
    ids = [m["videoId"] for m in ordered]
    if k == "clean":
        check(len(ids) < len(original) and ids == [v for v in original if v in items])
    if k == "undo":
        before = set(original)
        check(len(ids) > len(original) and original == [v for v in ids if v in before])
    return dict(state, members=ordered)


def merge(base, live, draft):
    result = dict(live)
    for field in ("name", "manual"):
        if draft[field] != base[field]:
            if live[field] not in (base[field], draft[field]):
                return None
            result[field] = draft[field]

    # 关系更换视为旧关系移除和新关系加入。共同幸存项决定可比较的顺序。
    def keys(p):
        return [(m["videoId"], m["relation"]) for m in p["members"]]

    old, left, right = map(keys, (base, live, draft))
    known = set(old)
    shared = known.intersection(left, right)
    original, a, b = ([x for x in seq if x in shared] for seq in (old, left, right))
    # 以共同幸存项的原位置为准，合并互不相交的置换及两端相同的移动。
    order = []
    for before, current, incoming in zip(original, a, b):
        if current != before and incoming != before and current != incoming:
            return None
        order.append(incoming if current == before else current)
    if len(set(order)) != len(order):
        return None
    # 追加永远跟在重排之后。中间插回需要保留锚点，否则保留整份冲突稿。
    slots = {}
    used = {v for v, _ in order}
    for seq, projected in ((left, a), (right, b)):
        anchor = None
        for item in reversed(seq):
            if item in shared:
                anchor = item
            elif item not in known and item[0] not in used:
                if anchor and projected != order:
                    return None
                used.add(item[0])
                slots.setdefault(anchor, []).append(item)
    merged = []
    for item in order + [None]:
        merged.extend(reversed(slots.get(item, [])))
        if item:
            merged.append(item)
    result["members"] = [dict(videoId=v, relation=r, ordinal=i) for i, (v, r) in enumerate(merged)]
    return result
