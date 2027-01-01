#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""GitHub 同步检查 + 原子提交（「上滑」项目用）。

用法：
  set GITHUB_TOKEN=...                                # Windows
  export GITHUB_TOKEN=...                             # bash
  python tools/gh_sync_push.py status                 # 远端 vs 本地 差异清单
  python tools/gh_sync_push.py pull [path ...]        # 把远端拉到本地并更新基线
  python tools/gh_sync_push.py push "v16.8: 摘要" [path ...]

规则：
  * 远端自上次同步后有改动 → push 直接退出 1 并列出文件，先 pull/合并再看 diff。
  * push 走 Git Data API：tree + commit + ref 一次原子提交，比逐文件 PUT 快。
  * 基线保存在仓库根 .gh_state.json（已写进 .gitignore，不进版本库）。
"""
import base64
import hashlib
import json
import os
import ssl
import sys
import urllib.error
import urllib.request

OWNER = "mosu8888"
REPO = "Fuck-Video-AD"
BRANCH = "main"
API = "https://api.github.com"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
STATE = os.path.join(ROOT, ".gh_state.json")

IGNORE_DIRS = {"build", "out", "gen", ".git", ".gradle", ".idea", ".dsh"}
IGNORE_SUFFIX = (".apk", ".aab", ".dex", ".class", ".keystore", ".jks", ".p12", ".pfx", ".pyc")
IGNORE_FILES = {
    "key.properties", "signing.properties", "local.properties",
    ".gh_state.json", "Thumbs.db", ".DS_Store",
}

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

_CTX = ssl.create_default_context()
_CTX.check_hostname = False
_CTX.verify_mode = ssl.CERT_NONE


def _token():
    t = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if not t:
        sys.exit("缺 GITHUB_TOKEN 环境变量")
    return t.strip()


def api(method, path, data=None):
    req = urllib.request.Request(
        API + path, method=method,
        headers={
            "Authorization": "Bearer " + _token(),
            "Accept": "application/vnd.github+json",
            "User-Agent": "shanghua-sync",
            "X-GitHub-Api-Version": "2022-11-28",
        },
    )
    if data is not None:
        req.data = json.dumps(data).encode("utf-8")
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=90, context=_CTX) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")
        return e.code, {"_error": body[:400]}


def blob_sha(data):
    h = hashlib.sha1()
    h.update(b"blob %d\0" % len(data))
    h.update(data)
    return h.hexdigest()


def local_files():
    out = {}
    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = [d for d in dirnames if d not in IGNORE_DIRS]
        for fn in filenames:
            if fn in IGNORE_FILES or fn.lower().endswith(IGNORE_SUFFIX):
                continue
            p = os.path.join(dirpath, fn)
            rel = os.path.relpath(p, ROOT).replace("\\", "/")
            try:
                with open(p, "rb") as f:
                    out[rel] = blob_sha(f.read())
            except OSError:
                pass
    return out


def remote():
    st, ref = api("GET", "/repos/%s/%s/git/ref/heads/%s" % (OWNER, REPO, BRANCH))
    if st != 200:
        sys.exit("读 ref 失败 %s %s" % (st, ref.get("_error", "")))
    head = ref["object"]["sha"]
    st, commit = api("GET", "/repos/%s/%s/git/commits/%s" % (OWNER, REPO, head))
    if st != 200:
        sys.exit("读 commit 失败 %s %s" % (st, commit.get("_error", "")))
    tree = commit["tree"]["sha"]
    st, tr = api("GET", "/repos/%s/%s/git/trees/%s?recursive=1" % (OWNER, REPO, tree))
    if st != 200:
        sys.exit("读 tree 失败 %s %s" % (st, tr.get("_error", "")))
    files = {x["path"]: x["sha"] for x in tr.get("tree", []) if x.get("type") == "blob"}
    return head, tree, files


def load_state():
    try:
        with open(STATE, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def save_state(tree, files):
    with open(STATE, "w", encoding="utf-8") as f:
        json.dump({"tree": tree, "files": files}, f, ensure_ascii=False, indent=1, sort_keys=True)


def _remote_changes(rfiles, base):
    """远端相对基线（上次同步）的改动：新增/修改/删除。"""
    added = [p for p in rfiles if p not in base]
    changed = [p for p in rfiles if p in base and rfiles[p] != base[p]]
    removed = [p for p in base if p not in rfiles]
    return added, changed, removed


def cmd_status():
    head, tree, rfiles = remote()
    st = load_state()
    base = st.get("files", {})
    print("远端 main: %s  tree: %s  files: %d" % (head[:10], tree[:10], len(rfiles)))
    if not base:
        print("基线为空（首次用）：只做本地 vs 远端对比")
    added, changed, removed = _remote_changes(rfiles, base)
    if base:
        for p in added:
            print("  远端新增 " + p)
        for p in changed:
            print("  远端修改 " + p)
        for p in removed:
            print("  远端删除 " + p)
    lfiles = local_files()
    for p in sorted(lfiles):
        l, r = lfiles[p], rfiles.get(p)
        if r is None:
            print("  本地新增 " + p)
        elif l != r:
            print("  本地修改 " + p)
    if base and not (added or changed or removed):
        print("  远端自上次同步后没有改动")
    return head, tree, rfiles


def cmd_pull(paths):
    head, tree, rfiles = remote()
    st = load_state()
    base = dict(st.get("files", {}))
    targets = paths or sorted(rfiles)
    n = 0
    for p in targets:
        sha = rfiles.get(p)
        if sha is None:
            print("  远端没有 " + p)
            continue
        stt, blob = api("GET", "/repos/%s/%s/git/blobs/%s" % (OWNER, REPO, sha))
        if stt != 200:
            print("  拉取失败 " + p + " " + str(stt))
            continue
        data = base64.b64decode(blob["content"])
        dst = os.path.join(ROOT, p.replace("/", os.sep))
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        with open(dst, "wb") as f:
            f.write(data)
        base[p] = sha
        n += 1
        print("  拉取 " + p + " (%d B)" % len(data))
    # 基线 = 远端全量 sha（不是只存拉过的文件，否则 status 会把其余都报成远端新增）
    save_state(tree, dict(rfiles))
    print("pull 完成 %d 个文件，基线 tree=%s" % (n, tree[:10]))


def cmd_push(message, paths, force=False):
    head, tree, rfiles = remote()
    st = load_state()
    base = st.get("files", {})
    added, changed, removed = _remote_changes(rfiles, base)
    conflicts = added + changed + removed if base else []
    if conflicts and not force:
        print("冲突：远端自上次同步后有改动，先 pull 合并再 push：")
        for p in conflicts:
            print("  " + p)
        sys.exit(1)
    if added:
        print("提示：远端新增 %d 个文件（不会被覆盖）" % len(added))

    lfiles = local_files()
    targets = paths or sorted(lfiles)
    todo = []
    for p in targets:
        lp = os.path.join(ROOT, p.replace("/", os.sep))
        if not os.path.isfile(lp):
            print("  跳过（本地没有）" + p)
            continue
        if lfiles.get(p) == rfiles.get(p):
            continue
        todo.append(p)
    if not todo:
        print("没有要提交的改动")
        save_state(tree, rfiles)
        return

    entries = []
    for p in todo:
        with open(os.path.join(ROOT, p.replace("/", os.sep)), "rb") as f:
            data = f.read()
        if b"\0" in data:
            stt, blob = api("POST", "/repos/%s/%s/git/blobs" % (OWNER, REPO),
                            {"content": base64.b64encode(data).decode(), "encoding": "base64"})
            if stt not in (200, 201):
                sys.exit("建 blob 失败 %s %s" % (p, blob.get("_error", "")))
            entries.append({"path": p, "mode": "100644", "type": "blob", "sha": blob["sha"]})
        else:
            entries.append({"path": p, "mode": "100644", "type": "blob",
                            "content": data.decode("utf-8")})

    stt, nt = api("POST", "/repos/%s/%s/git/trees" % (OWNER, REPO),
                  {"base_tree": tree, "tree": entries})
    if stt not in (200, 201):
        sys.exit("建 tree 失败 %s %s" % (stt, nt.get("_error", "")))
    stt, nc = api("POST", "/repos/%s/%s/git/commits" % (OWNER, REPO),
                  {"message": message, "tree": nt["sha"], "parents": [head]})
    if stt not in (200, 201):
        sys.exit("建 commit 失败 %s %s" % (stt, nc.get("_error", "")))
    stt, nr = api("PATCH", "/repos/%s/%s/git/refs/heads/%s" % (OWNER, REPO, BRANCH),
                  {"sha": nc["sha"], "force": False})
    if stt != 200:
        print("ref 更新失败（远端可能刚被推过）：%s" % nr.get("_error", "")[:200])
        sys.exit(1)

    newfiles = dict(rfiles)
    for p in todo:
        newfiles[p] = lfiles.get(p, rfiles.get(p))
    save_state(nt["sha"], newfiles)
    print("已提交 %s -> %s  (%d 个文件)" % (message, nc["sha"][:10], len(todo)))
    for p in todo:
        print("  " + p)


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 1
    cmd = argv[1]
    if cmd == "status":
        cmd_status()
    elif cmd == "pull":
        cmd_pull(argv[2:])
    elif cmd == "push":
        if len(argv) < 3:
            print("用法: push \"vX.Y: 摘要\" [path ...]")
            return 1
        rest = argv[3:]
        force = "--force" in rest
        paths = [p for p in rest if p != "--force"]
        cmd_push(argv[2], paths, force)
    else:
        print(__doc__)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
