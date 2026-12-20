import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import mirror  # noqa: E402
from mirror import MirrorError, Row  # noqa: E402

A, B = "a" * 64, "b" * 64
HF = "https://huggingface.co/o/r/resolve/rev1/dir/f.gguf"
GH = "https://github.com/o/r/releases/download/v1/tool.zip"
E5 = "https://huggingface.co/intfloat/multilingual-e5-large-instruct/resolve/274baa43b0e13e37fafa6428dbc7938e62e5c439/model.safetensors"
E5_FILE = "multilingual-e5-large-instruct-Q8_0.gguf"
TABLE = os.path.join(os.path.dirname(__file__), "..", "mirror", "mirror.tsv")


def hf_row(sha=B, file="f.gguf"):
    return Row("hf", HF, file, sha, 10)


class MirrorTest(unittest.TestCase):
    def test_upstream_mismatch_stops(self):
        tree = [{"path": "dir/f.gguf", "lfs": {"oid": A}}]
        up = mirror.upstream_sha(hf_row(B), tree)
        self.assertEqual(up, A)
        with self.assertRaisesRegex(MirrorError, "f.gguf"):
            mirror.check(hf_row(B), B, up)

    def test_downloaded_mismatch_stops(self):
        with self.assertRaisesRegex(MirrorError, "f.gguf"):
            mirror.check(hf_row(B), A, B)

    def test_all_agree_passes(self):
        mirror.check(hf_row(B), B, B)

    def test_hf_file_missing_from_tree_stops(self):
        with self.assertRaisesRegex(MirrorError, "f.gguf"):
            mirror.upstream_sha(hf_row(), [])

    def test_hf_non_lfs_file_checked_by_git_blob_sha1(self):
        import hashlib
        data = b"hello"
        blob = hashlib.sha1(b"blob 5\0hello").hexdigest()
        row = Row("release", HF, "f.json", hashlib.sha256(data).hexdigest(), 5)
        up = mirror.upstream_sha(row, [{"path": "dir/f.gguf", "oid": blob}])
        self.assertEqual(up, blob)
        import tempfile
        with tempfile.NamedTemporaryFile() as f:
            f.write(data)
            f.flush()
            self.assertEqual(mirror.git_blob_sha1(f.name), blob)
            mirror.check(row, row.sha256, up, blob)
        with self.assertRaisesRegex(MirrorError, "f.json"):
            mirror.check(row, row.sha256, up, "0" * 40)

    def test_release_rerun_skips_asset_with_same_digest(self):
        r1 = Row("release", GH, "tool.zip", A, 10)
        existing = mirror.assets_existing([{"name": "tool.zip", "digest": "sha256:" + A}])
        self.assertEqual(mirror.plan_uploads([r1], existing), [])
        with self.assertRaisesRegex(MirrorError, "tool.zip"):
            mirror.plan_uploads([r1], mirror.assets_existing([{"name": "tool.zip"}]))

    def test_summary_line_same_format_for_uploaded_and_skipped(self):
        self.assertEqual(mirror.summary_line("org/r", "c0ffee", "f.gguf"), "org/r@c0ffee f.gguf")

    def test_github_digest_used_when_present(self):
        row = Row("release", GH, "tool.zip", A, 10)
        assets = [{"name": "tool.zip", "digest": "sha256:" + A}]
        self.assertEqual(mirror.upstream_sha(row, assets), A)
        bad = [{"name": "tool.zip", "digest": "sha256:" + B}]
        with self.assertRaisesRegex(MirrorError, "tool.zip"):
            mirror.check(row, A, mirror.upstream_sha(row, bad))

    def test_github_digest_absent_falls_back_to_pin(self):
        row = Row("release", GH, "tool.zip", A, 10)
        up = mirror.upstream_sha(row, [{"name": "tool.zip"}])
        self.assertIsNone(up)
        mirror.check(row, A, up)  # the app pin alone, verified against the download

    def test_github_asset_missing_upstream_stops(self):
        row = Row("release", GH, "tool.zip", A, 10)
        with self.assertRaisesRegex(MirrorError, "tool.zip"):
            mirror.upstream_sha(row, [{"name": "other.zip", "digest": "sha256:" + A}])

    def test_converter_runs_without_tokens(self):
        env = mirror.converter_env({"PATH": "/bin", "HF_TOKEN": "x", "GH_TOKEN": "y", "GITHUB_TOKEN": "z"})
        self.assertEqual(env, {"PATH": "/bin"})

    def test_rerun_skips_same_sha(self):
        r1, r2 = hf_row(A, "one"), hf_row(B, "two")
        self.assertEqual(mirror.plan_uploads([r1, r2], {r1.file: r1.sha256}), [r2])

    def test_existing_with_other_sha_stops(self):
        r1 = hf_row(A, "one")
        with self.assertRaisesRegex(MirrorError, "one"):
            mirror.plan_uploads([r1], {"one": B})
        with self.assertRaisesRegex(MirrorError, "one"):
            mirror.plan_uploads([r1], {"one": None})  # present but unverifiable: never overwrite

    def test_release_row_over_2gb_refused(self):
        big = Row("release", GH, "big.zip", A, 2 * 1024**3 + 1)
        with self.assertRaisesRegex(MirrorError, "big.zip"):
            mirror.plan_uploads([big], {})

    def test_table_matches_rows(self):
        rows = mirror.read_table(TABLE)
        self.assertGreater(len(rows), 15)
        self.assertEqual(len({r.file for r in rows}), len(rows))
        for r in rows:
            self.assertRegex(r.sha256, r"^[0-9a-f]{64}$")
            self.assertGreater(r.size, 0)
            self.assertIn(r.kind, ("hf", "release", "convert"))
            if r.kind == "convert":
                self.assertIn(r.file, mirror.CONVERT)
            if r.kind in ("hf", "convert"):
                mirror.hf_parts(r.url)
            else:
                self.assertLessEqual(r.size, mirror.RELEASE_MAX_BYTES, r.file)

    def test_repo_card_names_upstream_and_licence(self):
        card = mirror.repo_card(hf_row(), licence="apache-2.0")
        self.assertTrue(card.startswith("---\nlicense: apache-2.0\n---"))
        self.assertIn("https://huggingface.co/o/r/tree/rev1", card)

    def test_converted_file_goes_to_a_gguf_repo_named_after_its_source(self):
        self.assertEqual(mirror.dest_repo(Row("convert", E5, E5_FILE, A, 10)), "multilingual-e5-large-instruct-GGUF")
        self.assertEqual(mirror.dest_repo(hf_row()), "r")

    def test_convert_source_checked_against_the_recipe_not_the_output(self):
        row = Row("convert", E5, E5_FILE, A, 10)
        src = mirror.CONVERT[E5_FILE]["source_sha256"]
        up = mirror.upstream_sha(row, [{"path": "model.safetensors", "lfs": {"oid": src}}])
        mirror.check_upstream(row, up)
        with self.assertRaisesRegex(MirrorError, E5_FILE):
            mirror.check_upstream(row, B)

    def test_upstream_check_uses_the_pin_for_copied_files(self):
        mirror.check_upstream(hf_row(B), B)
        mirror.check_upstream(hf_row(B), None)
        with self.assertRaisesRegex(MirrorError, "f.gguf"):
            mirror.check_upstream(hf_row(B), A)

    def test_convert_source_folder_is_named_after_the_upstream_repo(self):
        # convert_hf_to_gguf writes the folder name into general.basename, so it must not depend on the machine
        self.assertEqual(mirror.source_dir(Row("convert", E5, E5_FILE, A, 10), "w"),
                         os.path.join("w", "source", "multilingual-e5-large-instruct"))

    def test_wrong_converter_checkout_stops(self):
        row = Row("convert", E5, E5_FILE, A, 10)
        mirror.check_converter(row, mirror.CONVERT[E5_FILE]["llama_cpp"])
        with self.assertRaisesRegex(MirrorError, E5_FILE):
            mirror.check_converter(row, "0" * 40)

    def test_repo_card_for_converted_file_names_source_and_converter(self):
        card = mirror.repo_card(Row("convert", E5, E5_FILE, A, 10), licence="mit")
        self.assertTrue(card.startswith("---\nlicense: mit\n---"))
        self.assertIn("https://huggingface.co/intfloat/multilingual-e5-large-instruct/tree/274baa43b0e13e37fafa6428dbc7938e62e5c439", card)
        self.assertIn(mirror.CONVERT[E5_FILE]["llama_cpp"], card)
        self.assertIn("q8_0", card)

    def test_hf_access_needs_membership_of_the_org(self):
        mirror.check_hf_access({"name": "me", "orgs": [{"name": "sophiloop"}]}, "sophiloop")
        with self.assertRaisesRegex(MirrorError, "sophiloopp"):
            mirror.check_hf_access({"name": "me", "orgs": [{"name": "sophiloop"}]}, "sophiloopp")

    def test_hf_access_needs_a_token_that_can_write_to_the_org(self):
        org = lambda role: [{"name": "sophiloop", "roleInOrg": role}]  # noqa: E731
        fine = lambda perms: {"accessToken": {"role": "fineGrained", "fineGrained": {  # noqa: E731
            "scoped": [{"entity": {"type": "org", "name": "sophiloop"}, "permissions": perms}]}}}
        mirror.check_hf_access({"name": "me", "orgs": org("admin"), "auth": {"accessToken": {"role": "write"}}}, "sophiloop")
        mirror.check_hf_access({"name": "me", "orgs": org("write"), "auth": fine(["repo.content.read", "repo.write"])}, "sophiloop")
        for who in ({"name": "me", "orgs": org("read"), "auth": {"accessToken": {"role": "write"}}},
                    {"name": "me", "orgs": org("admin"), "auth": {"accessToken": {"role": "read"}}},
                    {"name": "me", "orgs": org("admin"), "auth": fine(["repo.content.read"])}):
            with self.assertRaisesRegex(MirrorError, "sophiloop"):
                mirror.check_hf_access(who, "sophiloop")

    def test_release_found_among_drafts_and_a_draft_stops(self):
        rels = [{"tag_name": "mirror-v1", "draft": False, "assets": [{"name": "t.zip", "digest": "sha256:" + A}]}]
        self.assertEqual(mirror.find_release(rels, "mirror-v1"), {"t.zip": A})
        self.assertIsNone(mirror.find_release(rels, "mirror-v2"))
        with self.assertRaisesRegex(MirrorError, "draft"):
            mirror.find_release([{"tag_name": "mirror-v1", "draft": True, "assets": []}], "mirror-v1")

    def test_dry_run_uploads_nothing_and_lists_every_file(self):
        import hashlib, tempfile, types
        from unittest import mock
        data = b"model bytes"
        sha = hashlib.sha256(data).hexdigest()
        rows = [Row("hf", HF, "f.gguf", sha, len(data), "mit"), Row("release", GH, "tool.zip", sha, len(data), "mit")]
        calls = []

        class Api:
            def __init__(self, *a, **k): pass
            def whoami(self): return {"name": "me", "orgs": [{"name": "org"}]}
            def list_repo_tree(self, *a, **k): raise type("RepositoryNotFoundError", (Exception,), {})()
            def __getattr__(self, name):  # create_repo, upload_file, ...
                return lambda *a, **k: calls.append(name)

        def fake_download(url, dest):
            open(dest, "wb").write(data)
            return sha
        with tempfile.TemporaryDirectory() as work, \
                mock.patch.dict(sys.modules, {"huggingface_hub": types.SimpleNamespace(HfApi=Api)}), \
                mock.patch.object(mirror, "read_table", return_value=rows), \
                mock.patch.object(mirror, "upstream_listing", side_effect=lambda r: [{"path": "dir/f.gguf", "lfs": {"oid": sha}}] if r.kind == "hf" else [{"name": "tool.zip", "digest": "sha256:" + sha}]), \
                mock.patch.object(mirror, "release_existing", return_value=None), \
                mock.patch.object(mirror, "download", side_effect=fake_download), \
                mock.patch.object(mirror, "_gh", side_effect=lambda *a: calls.append("gh")), \
                mock.patch.object(sys, "argv", ["mirror.py", "--hf-org", "org", "--release-tag", "mirror-v1", "--github-repo", "o/r", "--work", work, "--dry-run"]), \
                mock.patch("builtins.print") as out:
            mirror.main()
        self.assertEqual(calls, [])
        printed = out.call_args[0][0]
        self.assertIn("org/r f.gguf (dry run)", printed)
        self.assertIn("release mirror-v1 tool.zip (dry run)", printed)

    def test_hf_parts(self):
        self.assertEqual(mirror.hf_parts(HF), ("o/r", "rev1", "dir/f.gguf"))


if __name__ == "__main__":
    unittest.main()
