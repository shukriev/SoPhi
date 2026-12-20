#!/usr/bin/env python3
"""Copy the exact files the companion app pins into mirrors we control.

hf rows      -> a model repo in our Hugging Face org, named after the upstream repo
release rows -> a GitHub release in this repo (GitHub caps assets at 2 GiB)
convert rows -> a GGUF we build from the publisher's own weights (recipe in CONVERT), uploaded to
                <org>/<source repo>-GGUF only if it hashes to the pin; the url is the source weights file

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
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass

RELEASE_MAX_BYTES = 2 * 1024**3

# How each converted file is built. The output is deterministic: the same inputs give the pinned sha256.
CONVERT = {
    "multilingual-e5-large-instruct-Q8_0.gguf": {
        "source_sha256": "dd6b6e4f52db0a7aff83a13d10e6c5342ef9f6ab799bad3221f4b35ef390fa85",  # model.safetensors
        "source_files": ["config.json", "model.safetensors", "modules.json", "sentencepiece.bpe.model",
                         "special_tokens_map.json", "tokenizer_config.json", "tokenizer.json", "1_Pooling/config.json"],
        "llama_cpp": "7b923e60af99239b876f33c192b736623ab573cf",
        "outtype": "q8_0",
    },
}


class MirrorError(Exception):
    pass


@dataclass(frozen=True)
class Row:
    kind: str  # "hf", "release" or "convert": where the file goes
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
    """The hash the upstream itself reports: sha256 (64 hex), or a git blob sha1 (40 hex) for a non-LFS HF file.

    HF (tree listing of dicts with path, lfs.oid, oid): a path missing from the tree is an error.
    GitHub (release assets list with name and digest "sha256:<hex>"): None when no digest is
    published, so the app pin alone is checked (Ruling A)."""
    if "huggingface.co" in row.url:
        path = hf_parts(row.url)[2]
        for e in tree:
            if e.get("path") == path:
                return (e.get("lfs") or {}).get("oid") or e["oid"]
        raise MirrorError(f"{row.file}: not in the upstream tree at the pinned revision")
    name = gh_parts(row.url)[2]
    for a in tree:
        if a.get("name") == name:
            d = a.get("digest") or ""
            return d[len("sha256:"):] if d.startswith("sha256:") else None
    raise MirrorError(f"{row.file}: not among the upstream release's assets")


def dest_repo(row):
    """The model repo name in our org: the upstream's, or <source>-GGUF for a file we convert."""
    name = hf_parts(row.url)[0].split("/")[1]
    return name + "-GGUF" if row.kind == "convert" else name


def check_upstream(row, upstream):
    """The upstream's own sha256 must equal what we pin: the file itself, or a converted file's source."""
    if upstream is None or len(upstream) != 64:
        return  # no digest published, or a git blob sha1 (checked against the download later)
    want = CONVERT[row.file]["source_sha256"] if row.kind == "convert" else row.sha256
    if upstream != want:
        raise MirrorError(f"{row.file}: upstream reports {upstream}, we pin {want}")


def check_converter(row, head):
    want = CONVERT[row.file]["llama_cpp"]
    if head != want:
        raise MirrorError(f"{row.file}: llama.cpp checkout is {head}, the recipe needs {want}")


def _guard_size(row):
    if row.kind == "release" and row.size > RELEASE_MAX_BYTES:
        raise MirrorError(f"{row.file}: {row.size} bytes is over GitHub's 2 GiB release asset limit")


def git_blob_sha1(path):
    h = hashlib.sha1(b"blob %d\0" % os.path.getsize(path))
    with open(path, "rb") as f:
        while chunk := f.read(1 << 20):
            h.update(chunk)
    return h.hexdigest()


def check(row, downloaded_sha, upstream, blob_sha1=None):
    """upstream None = a GitHub asset with no digest (the app pin and the download still must agree).
    A 40-hex upstream is a git blob sha1 (non-LFS HF file): it must equal blob_sha1 of the download."""
    _guard_size(row)
    if upstream is not None and len(upstream) == 40:
        if blob_sha1 != upstream:
            raise MirrorError(f"{row.file}: downloaded git blob {blob_sha1}, upstream reports {upstream}")
    elif upstream is not None and upstream != row.sha256:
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
    src = f"https://huggingface.co/{repo}/tree/{rev}"
    if row.kind == "convert":
        c = CONVERT[row.file]
        body = (f"A GGUF built from the publisher's own weights at {src} with llama.cpp "
                f"{c['llama_cpp']} (`convert_hf_to_gguf.py --outtype {c['outtype']}`, mirror/convert-requirements.txt), "
                f"so SoPhi Companion can download it from a source we control. The build is reproducible: "
                f"`{row.file}` has SHA-256 {row.sha256}.")
    else:
        body = (f"A byte-for-byte copy of files from {src} "
                f"kept so SoPhi Companion can download them from a source we control.")
    return (
        f"---\nlicense: {licence}\n---\n"
        f"# {dest_repo(row)} (mirror)\n\n{body} "
        f"See the upstream page for the model card and licence.\n"
    )


# ---- network and publishing (not unit tested) ----

def _get_json_uncached(url):
    headers = {"User-Agent": "sophi-mirror"}
    if url.startswith("https://api.github.com/") and os.environ.get("GH_TOKEN"):
        headers["Authorization"] = "Bearer " + os.environ["GH_TOKEN"]
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.load(r)


_get_json = functools.lru_cache(maxsize=None)(_get_json_uncached)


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


def file_sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while chunk := f.read(1 << 20):
            h.update(chunk)
    return h.hexdigest()


def source_dir(row, work):
    """convert_hf_to_gguf names the model (general.basename etc.) after this folder: keep it the upstream repo's name."""
    return os.path.join(work, "source", hf_parts(row.url)[0].split("/")[1])


def converter_env(env):
    """The converter is third-party code: it gets no tokens."""
    return {k: v for k, v in env.items() if k not in ("HF_TOKEN", "GH_TOKEN", "GITHUB_TOKEN")}


def build(row, work, llama_cpp):
    """Convert the publisher's weights with the pinned llama.cpp; returns the output path (not yet checked)."""
    from huggingface_hub import snapshot_download
    c = CONVERT[row.file]
    check_converter(row, subprocess.run(["git", "-C", llama_cpp, "rev-parse", "HEAD"], check=True,
                                        capture_output=True, text=True).stdout.strip())
    repo, rev, weights = hf_parts(row.url)
    src = source_dir(row, work)
    snapshot_download(repo, revision=rev, allow_patterns=c["source_files"], local_dir=src)
    missing = [f for f in c["source_files"] if not os.path.isfile(os.path.join(src, f))]
    if missing:
        raise MirrorError(f"{row.file}: source files missing upstream: {missing}")
    if file_sha256(os.path.join(src, weights)) != c["source_sha256"]:
        raise MirrorError(f"{row.file}: downloaded {weights} does not match {c['source_sha256']}")
    out = os.path.join(work, row.file)
    subprocess.run([sys.executable, os.path.join(llama_cpp, "convert_hf_to_gguf.py"), src,
                    "--outtype", c["outtype"], "--outfile", out], check=True, env=converter_env(os.environ))
    shutil.rmtree(src)
    return out


def _gh(*args):
    p = subprocess.run(["gh", *args], capture_output=True, text=True)
    if p.returncode:
        raise MirrorError(f"gh {args[0]} {args[1]} failed: {p.stderr.strip()}")
    return p.stdout


def assets_existing(assets):
    """file -> sha256 of what a release already holds (None = no digest published)."""
    return {a["name"]: (a.get("digest") or "")[len("sha256:"):] or None for a in assets}


def find_release(releases, tag):
    """file -> sha256 of the release with this tag, None if there is none. A draft is what an interrupted
    `gh release create` leaves behind (the tags endpoint can't see it): stop rather than make a second one."""
    for rel in releases:
        if rel.get("tag_name") == tag:
            if rel.get("draft"):
                raise MirrorError(f"release {tag} is a draft left by an interrupted run; delete it and run again")
            return assets_existing(rel["assets"])
    return None


def release_existing(repo, tag):
    """The release's assets from the REST API (which carries digests and, with our token, drafts)."""
    # ponytail: first 100 releases only (newest first); page if this repo ever has more
    return find_release(_get_json_uncached(f"https://api.github.com/repos/{repo}/releases?per_page=100"), tag)


def check_hf_access(who, org):
    """A bad token or a mistyped org must stop the run before anything is downloaded, not at the first upload."""
    member = next((o for o in who.get("orgs", []) if o.get("name") == org), None)
    if org != who.get("name") and member is None:
        raise MirrorError(f"the HF token ({who.get('name')}) is not a member of {org}")
    if member is not None and member.get("roleInOrg") in ("read",):
        raise MirrorError(f"{who.get('name')} has the read role in {org}: it needs write or admin to create repos")
    token = (who.get("auth") or {}).get("accessToken") or {}
    if token.get("role") == "read":
        raise MirrorError(f"the HF token is read-only: give it write access to {org}")
    if token.get("role") == "fineGrained":
        scoped = (token.get("fineGrained") or {}).get("scoped", [])
        perms = {p for e in scoped if (e.get("entity") or {}).get("name") == org for p in e.get("permissions", [])}
        if "repo.write" not in perms:
            raise MirrorError(f"the HF token has no repo write permission for {org} (has {sorted(perms) or 'none'}): "
                              "tick 'Write access to contents/settings of all repos' for that org")


def summary_line(rid, commit, file):
    """What Task 2 pins: <org>/<repo>@<commit> <file>."""
    return f"{rid}@{commit} {file}"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--table", default="mirror/mirror.tsv")
    ap.add_argument("--hf-org", required=True)
    ap.add_argument("--release-tag", required=True)
    ap.add_argument("--github-repo", default=os.environ.get("GITHUB_REPOSITORY", ""))
    ap.add_argument("--work", default="mirror-work")
    ap.add_argument("--llama-cpp", default="llama.cpp", help="llama.cpp checkout at the CONVERT recipe's commit")
    ap.add_argument("--dry-run", action="store_true", help="download and check everything, upload nothing")
    a = ap.parse_args()
    from huggingface_hub import HfApi  # only the real run needs it

    rows = read_table(a.table)
    for r in rows:
        _guard_size(r)
    os.makedirs(a.work, exist_ok=True)

    # Phase 1: no uploads and no big downloads. Pins vs what each upstream reports, then what the mirror already holds.
    for r in rows:
        check_upstream(r, upstream_sha(r, upstream_listing(r)))
    api = HfApi()
    if os.environ.get("HF_TOKEN") or not a.dry_run:
        check_hf_access(api.whoami(), a.hf_org)
    hf_todo, hf_existing = {}, {}
    to_hf = [r for r in rows if r.kind in ("hf", "convert")]
    for repo in sorted({dest_repo(r) for r in to_hf}):
        group = [r for r in to_hf if dest_repo(r) == repo]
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
            if r.kind == "convert":
                path = build(r, a.work, a.llama_cpp)
                check(r, file_sha256(path), None)  # the source was checked in build(); this pins the output
            else:
                path = os.path.join(a.work, r.file)
                sha = download(r.url, path)
                up = upstream_sha(r, upstream_listing(r))
                check(r, sha, up, git_blob_sha1(path) if up and len(up) == 40 else None)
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
                summary.append(summary_line(rid, info.oid, r.file))
                hf_existing[rid][r.file] = r.sha256
            os.remove(path)
            if a.dry_run:
                summary.append(f"{rid} {r.file} (dry run)")
        for r in group:
            if r not in todo:
                summary.append(summary_line(rid, api.repo_info(rid).sha, r.file))  # already mirrored: current head
    staged = []
    for r in rel_todo:
        path = os.path.join(a.work, r.file)
        up = upstream_sha(r, upstream_listing(r))
        check(r, download(r.url, path), up, git_blob_sha1(path) if up and len(up) == 40 else None)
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
