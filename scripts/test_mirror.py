import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import mirror  # noqa: E402
from mirror import MirrorError, Row  # noqa: E402

A, B = "a" * 64, "b" * 64
HF = "https://huggingface.co/o/r/resolve/rev1/dir/f.gguf"
GH = "https://github.com/o/r/releases/download/v1/tool.zip"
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
            self.assertIn(r.kind, ("hf", "release"))
            if r.kind == "hf":
                mirror.hf_parts(r.url)
            else:
                self.assertLessEqual(r.size, mirror.RELEASE_MAX_BYTES, r.file)

    def test_repo_card_names_upstream_and_licence(self):
        card = mirror.repo_card(hf_row(), licence="apache-2.0")
        self.assertTrue(card.startswith("---\nlicense: apache-2.0\n---"))
        self.assertIn("https://huggingface.co/o/r/tree/rev1", card)

    def test_hf_parts(self):
        self.assertEqual(mirror.hf_parts(HF), ("o/r", "rev1", "dir/f.gguf"))


if __name__ == "__main__":
    unittest.main()
