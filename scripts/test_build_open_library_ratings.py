"""Offline fixture tests for the Open Library gzip pack builder."""
import gzip
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from build_open_library_ratings import build


SNAPSHOT = "2026-11-30"


class RatingPackTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.ratings = self.root / "ratings.gz"
        self.works = self.root / "works.gz"
        self.authors = self.root / "authors.gz"
        self.out = self.root / "pack.jsonl.gz"

    @staticmethod
    def data(path, lines):
        with gzip.open(path, "wt", encoding="utf-8", newline="\n") as out:
            out.write("\n".join(lines) + "\n")

    @staticmethod
    def record(kind, key, obj, revision=1):
        return f"/type/{kind}\t/{kind}s/{key}\t{revision}\t2026-11-29T00:00:00\t" + json.dumps(obj)

    def fixture(self):
        self.data(self.ratings, [
            "/works/OL2W\t/books/OL24M\t1\t2026-11-20",
            "/works/OL2W\t\\N\t4\t2026-11-21",
            "/works/OL2W\t\\N\t5\t2026-11-22",
            "/works/OL3W\t\\N\t5\t2026-11-22",  # no matching authors
            "/works/OL4W\t\\N\t5\t2026-11-22",  # no matching work
            "/works/OL5W\t\\N\t2\t2026-11-22",  # missing title
            "/works/OL2W\t\\N\t0\t2026-11-23",
            "/works/OL2W\t\\N\t6\t2026-11-23",
            "/books/OL2M\t\\N\t3\t2026-11-23",
            "malformed",
        ])
        key = {"author": {"key": "/authors/OL91A"}}
        self.data(self.works, [
            self.record("work", "OL2W", {
                "title": "Café des étoiles",
                "other_titles": ["Cafe\u0301 des étoiles", "Звёздное кафе"],
                "authors": [key, {"key": "/authors/OL92A"}, key],
                "description": "private-to-fixture description",
            }, revision=2),
            self.record("work", "OL2W", {"title": "Old title", "authors": [key]}),
            self.record("work", "OL3W", {"title": "No author", "authors": [{"key": "/authors/OL93A"}]}),
            self.record("work", "OL5W", {"title": "\t", "authors": [key]}),
            self.record("work", "OL82W", {"title": "Unrated work", "authors": [key]}),
        ])
        self.data(self.authors, [
            self.record("author", "OL91A", {"name": "Émilie Exemple", "alternate_names": [
                "Эмили Экзампль", "Émilie Exemple", "x" * 257,
            ], "bio": "private-to-fixture biography"}),
            self.record("author", "OL92A", {"name": "愛野 著者"}),
            self.record("author", "OL94A", {"name": "Unreferenced person"}),
        ])

    def test_cli_packs_only_public_matching_fields_and_is_deterministic(self):
        self.fixture()
        report = self.root / "coverage.json"
        cmd = [sys.executable, str(Path(__file__).with_name("build_open_library_ratings.py")),
               "--ratings", str(self.ratings), "--works", str(self.works), "--authors", str(self.authors),
               "--snapshot", SNAPSHOT, "--output", str(self.out), "--report", str(report)]
        result = subprocess.run(cmd, check=True, capture_output=True, text=True)
        stats = json.loads(result.stdout)
        self.assertEqual(json.loads(report.read_text()), stats)
        self.assertEqual(stats["valid_votes"], 6)
        self.assertEqual(stats["invalid_votes"], 4)
        self.assertEqual(stats["rated_works"], 4)
        self.assertEqual(stats["emitted_works"], 1)
        self.assertEqual(stats["emitted_votes"], 3)
        self.assertEqual(stats["rated_works_without_usable_titles"], 1)
        self.assertEqual(stats["rated_works_without_usable_authors"], 1)
        self.assertEqual(stats["rated_works_without_work_record"], 1)
        payload = gzip.decompress(self.out.read_bytes()).decode("utf-8")
        header, row = payload.splitlines()
        self.assertEqual(header, '{"booktorOpenLibraryRatings":1,"snapshot":"2026-11-30"}')
        self.assertEqual(json.loads(row), [
            "OL2W", 10, 3, ["Café des étoiles", "Звёздное кафе"],
            ["Émilie Exemple", "愛野 著者", "Эмили Экзампль"],
        ])
        self.assertNotIn("2026-11-20", payload)
        self.assertNotIn("OL24M", payload)
        self.assertNotIn("private-to-fixture", payload)
        first = self.out.read_bytes()
        build(self.ratings, self.works, self.authors, SNAPSHOT, self.out)
        self.assertEqual(self.out.read_bytes(), first)

    def test_truncated_dump_does_not_replace_existing_pack(self):
        self.fixture()
        self.out.write_bytes(b"untouched")
        self.authors.write_bytes(self.authors.read_bytes()[:-4])
        with self.assertRaises(EOFError):
            build(self.ratings, self.works, self.authors, SNAPSHOT, self.out)
        self.assertEqual(self.out.read_bytes(), b"untouched")

    def test_cannot_overwrite_input(self):
        self.fixture()
        with self.assertRaisesRegex(ValueError, "cannot be overwritten"):
            build(self.ratings, self.works, self.authors, SNAPSHOT, self.ratings)


if __name__ == "__main__":
    unittest.main()
