#!/usr/bin/env python3
"""Copy the exact files the companion app pins into mirrors we control.

hf rows      -> a model repo in our Hugging Face org, named after the upstream repo
release rows -> a GitHub release in this repo (GitHub caps assets at 2 GiB)

Safety rules: every file must match the app's pin, the upstream's own hash and the downloaded bytes;
all checks that need no big download run before the first upload; nothing on the mirror is ever
overwritten. The HF token is read by huggingface_hub from HF_TOKEN and is never printed.
"""
import argparse
import functools
import hashlib
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass

RELEASE_MAX_BYTES = 2 * 1024**3


class MirrorError(Exception):
    pass


@dataclass(frozen=True)
class Row:
    kind: str  # "hf" or "release": where the file goes
    url: str  # upstream; its host decides how the upstream hash is checked
    file: str
    sha256: str
    size: int
    licence: str = ""


def read_table(path):
    with open(path, encoding="utf-8") as f:
        lines = [ln.rstrip("\n") for ln in f if ln.strip()]
    rows = []
    for ln in lines[1:]:
        kind, url, file, sha, size, licence = ln.split("\t")
        rows.append(Row(kind, url, file, sha, int(size), licence))
    return rows


def hf_parts(url):
    m = re.fullmatch(r"https://huggingface\.co/([^/]+/[^/]+)/resolve/([^/]+)/(.+)", url)
    if not m:
        raise MirrorError(f"not a pinned Hugging Face url: {url}")
    return m.group(1), m.group(2), m.group(3)


def gh_parts(url):
    m = re.fullmatch(r"https://github\.com/([^/]+/[^/]+)/releases/download/([^/]+)/(.+)", url)
    if not m:
        raise MirrorError(f"not a GitHub release url: {url}")
    return m.group(1), urllib.parse.unquote(m.group(2)), urllib.parse.unquote(m.group(3))


def upstream_sha(row, tree):
    """The hash the upstream itself reports, or None when it reports none.

    tree: HF tree listing (dicts with path and lfs.oid) for huggingface.co urls, or a GitHub
    release's assets list (dicts with name and digest "sha256:<hex>") for github.com urls."""
    if "huggingface.co" in row.url:
        path = hf_parts(row.url)[2]
        for e in tree:
            if e.get("path") == path:
                return (e.get("lfs") or {}).get("oid")  # non-LFS files only carry a git sha1
        return None
    name = gh_parts(row.url)[2]
    for a in tree:
        if a.get("name") == name:
            d = a.get("digest") or ""
            return d[len("sha256:"):] if d.startswith("sha256:") else None
    return None


def _guard_size(row):
    if row.kind == "release" and row.size > RELEASE_MAX_BYTES:
        raise MirrorError(f"{row.file}: {row.size} bytes is over GitHub's 2 GiB release asset limit")


def check(row, downloaded_sha, upstream):
    """upstream None = the upstream reports no hash (the app pin and the download still must agree)."""
    _guard_size(row)
    if upstream is not None and upstream != row.sha256:
        raise MirrorError(f"{row.file}: upstream reports {upstream}, the app pins {row.sha256}")
    if downloaded_sha != row.sha256:
        raise MirrorError(f"{row.file}: downloaded {downloaded_sha}, expected {row.sha256}")


def plan_uploads(rows, existing):
    """Rows still to upload. existing maps file -> sha already on the mirror (None = present, hash unknown)."""
    todo = []
    for r in rows:
        _guard_size(r)
        if r.file in existing:
            if existing[r.file] != r.sha256:
                raise MirrorError(f"{r.file}: already on the mirror with a different or unknown hash; never overwritten")
            continue
        todo.append(r)
    return todo


def repo_card(row, licence):
    repo, rev, _ = hf_parts(row.url)
    return (
        f"---\nlicense: {licence}\n---\n"
        f"# {repo.split('/')[1]} (mirror)\n\n"
        f"A byte-for-byte copy of files from https://huggingface.co/{repo}/tree/{rev} "
        f"kept so SoPhi Companion can download them from a source we control. "
        f"See the upstream page for the model card and licence.\n"
    )


# ---- network and publishing (not unit tested) ----

@functools.lru_cache(maxsize=None)
def _get_json(url):
    headers = {"User-Agent": "sophi-mirror"}
    if url.startswith("https://api.github.com/") and os.environ.get("GH_TOKEN"):
        headers["Authorization"] = "Bearer " + os.environ["GH_TOKEN"]
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.load(r)


def upstream_listing(row):
    if "huggingface.co" in row.url:
        repo, rev, path = hf_parts(row.url)
        d = path.rpartition("/")[0]
        return _get_json(f"https://huggingface.co/api/models/{repo}/tree/{rev}" + (f"/{d}" if d else ""))
    repo, tag, _ = gh_parts(row.url)
    return _get_json(f"https://api.github.com/repos/{repo}/releases/tags/{urllib.parse.quote(tag)}")["assets"]


def upstream_license(row):
    repo, rev, _ = hf_parts(row.url)
    try:
        with urllib.request.urlopen(f"https://huggingface.co/{repo}/resolve/{rev}/LICENSE", timeout=60) as r:
            return r.read()
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise


def download(url, dest):
    h = hashlib.sha256()
    last = None
    for _ in range(3):
        try:
            h = hashlib.sha256()
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "sophi-mirror"}), timeout=60) as r, open(dest, "wb") as f:
                while chunk := r.read(1 << 20):
                    h.update(chunk)
                    f.write(chunk)
            return h.hexdigest()
        except OSError as e:
            last = e
    raise MirrorError(f"download failed for {url}: {last}")


def _gh(*args):
    return subprocess.run(["gh", *args], check=True, capture_output=True, text=True).stdout


def release_existing(repo, tag):
    try:
        out = _gh("release", "view", tag, "--repo", repo, "--json", "assets")
    except subprocess.CalledProcessError:
        return None  # no such release yet
    return {a["name"]: (a.get("digest") or "")[len("sha256:"):] or None for a in json.loads(out)["assets"]}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--table", default="mirror/mirror.tsv")
    ap.add_argument("--hf-org", required=True)
    ap.add_argument("--release-tag", required=True)
    ap.add_argument("--github-repo", default=os.environ.get("GITHUB_REPOSITORY", ""))
    ap.add_argument("--work", default="mirror-work")
    ap.add_argument("--dry-run", action="store_true", help="download and check everything, upload nothing")
    a = ap.parse_args()
    from huggingface_hub import HfApi  # only the real run needs it

    rows = read_table(a.table)
    for r in rows:
        _guard_size(r)
    os.makedirs(a.work, exist_ok=True)

    # Phase 1: no uploads and no big downloads. Pins vs what each upstream reports, then what the mirror already holds.
    for r in rows:
        check_pin = upstream_sha(r, upstream_listing(r))
        if check_pin is not None and check_pin != r.sha256:
            raise MirrorError(f"{r.file}: upstream reports {check_pin}, the app pins {r.sha256}")
    api = HfApi()
    hf_todo, hf_existing = {}, {}
    mirror_repo = lambda r: hf_parts(r.url)[0].split("/")[1]  # noqa: E731
    for repo in sorted({mirror_repo(r) for r in rows if r.kind == "hf"}):
        group = [r for r in rows if r.kind == "hf" and mirror_repo(r) == repo]
        rid = f"{a.hf_org}/{repo}"
        try:
            ex = {e.path: (e.lfs.sha256 if getattr(e, "lfs", None) else None) for e in api.list_repo_tree(rid, expand=True) if hasattr(e, "size")}
        except Exception as e:  # repo not created yet
            if type(e).__name__ not in ("RepositoryNotFoundError", "EntryNotFoundError"):
                raise
            ex = {}
        hf_existing[rid] = ex
        hf_todo[rid] = (group, plan_uploads(group, ex))
    rel_rows = [r for r in rows if r.kind == "release"]
    rel_ex = release_existing(a.github_repo, a.release_tag)
    rel_todo = plan_uploads(rel_rows, rel_ex or {})

    # Phase 2: one file at a time (the big ones don't fit on a runner together): download, verify, upload.
    summary = []
    for rid, (group, todo) in hf_todo.items():
        for r in group:
            if r not in todo:
                continue
            path = os.path.join(a.work, r.file)
            sha = download(r.url, path)
            check(r, sha, upstream_sha(r, upstream_listing(r)))
            if not a.dry_run:
                api.create_repo(rid, repo_type="model", exist_ok=True)
                if "README.md" not in hf_existing[rid]:
                    api.upload_file(path_or_fileobj=repo_card(r, r.licence).encode(), path_in_repo="README.md", repo_id=rid)
                    hf_existing[rid]["README.md"] = None
                if "LICENSE" not in hf_existing[rid]:
                    lic = upstream_license(r)
                    if lic is not None:  # the upstream's own file, as-is
                        api.upload_file(path_or_fileobj=lic, path_in_repo="LICENSE", repo_id=rid)
                    hf_existing[rid]["LICENSE"] = None
                info = api.upload_file(path_or_fileobj=path, path_in_repo=r.file, repo_id=rid)
                summary.append(f"{rid}@{info.oid} {r.file}")
                hf_existing[rid][r.file] = r.sha256
            os.remove(path)
        for r in group:
            if r not in todo:
                summary.append(f"{rid} {r.file} (already mirrored)")
    staged = []
    for r in rel_todo:
        path = os.path.join(a.work, r.file)
        check(r, download(r.url, path), upstream_sha(r, upstream_listing(r)))
        staged.append(path)
    if staged and not a.dry_run:
        if rel_ex is None:
            _gh("release", "create", a.release_tag, *staged, "--repo", a.github_repo, "--title", a.release_tag,
                "--notes", "Byte-for-byte copies of the programs and voice SoPhi Companion pins by SHA-256.")
        else:
            _gh("release", "upload", a.release_tag, *staged, "--repo", a.github_repo)  # no --clobber: never overwrite
    for p in staged:
        summary.append(f"release {a.release_tag} {os.path.basename(p)}" + (" (dry run)" if a.dry_run else ""))

    text = "\n".join(summary)
    print(text)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as f:
            f.write("```\n" + text + "\n```\n")


if __name__ == "__main__":
    try:
        main()
    except MirrorError as e:
        print(f"MIRROR STOPPED: {e}", file=sys.stderr)
        sys.exit(1)
