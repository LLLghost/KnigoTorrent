#!/usr/bin/env python3
"""Build Booktor's gzip JSONL ratings pack from https://openlibrary.org/developers/dumps."""

import argparse
from collections import Counter
from contextlib import contextmanager
from datetime import date
import gzip
import json
from pathlib import Path
import re
import sqlite3
import sys
import tempfile
import unicodedata

WORK = re.compile(rb"/works/OL([1-9][0-9]{0,12})W")
AUTHOR = re.compile(rb"/authors/OL([1-9][0-9]{0,17})A")
MAX_LINE = 16 * 1024**2
MAX_LABEL = 256
MAX_TITLES = 12
MAX_AUTHOR_LABELS = 16
MAX_AUTHORS = 12
# The Android pack importer shares these output limits.
MAX_PACK_ROWS = 2_000_000
MAX_PACK_LINE_UTF16 = 24_576
MAX_PACK_UTF16 = 512 * 1024**2
MAX_WORK_VOTES = 100_000_000
BATCH = 10_000
BITMASK = (1 << 25) - 1


class Membership:
    """Fixed-memory prefilter; SQLite verifies any possible matches."""

    def __init__(self):
        self.bits = bytearray((BITMASK + 1) // 8)

    def add(self, key):
        slot = key & BITMASK
        self.bits[slot >> 3] |= 1 << (slot & 7)

    def __contains__(self, key):
        slot = key & BITMASK
        return bool(self.bits[slot >> 3] & (1 << (slot & 7)))


def lines(path, stats, section):
    """Read TSV with bounded memory even when a record is abnormally large."""
    with gzip.open(path, "rb") as src:
        while raw := src.readline(MAX_LINE + 1):
            stats[section + "_rows"] += 1
            if len(raw) > MAX_LINE:
                stats[section + "_oversized"] += 1
                while raw and not raw.endswith(b"\n"):
                    raw = src.readline(MAX_LINE + 1)
                continue
            yield raw


def parse_id(raw, pattern):
    if isinstance(raw, str):
        try:
            raw = raw.encode("ascii")
        except UnicodeEncodeError:
            return None
    if not isinstance(raw, bytes):
        return None
    match = pattern.fullmatch(raw)
    return int(match[1]) if match else None


def labels(values, limit):
    found = {}
    for raw in values:
        if not isinstance(raw, str) or len(raw) > 4 * MAX_LABEL:
            continue
        value = " ".join(unicodedata.normalize("NFC", raw).split())
        if not value or len(value) > MAX_LABEL:
            continue
        if any(unicodedata.category(c) in ("Cc", "Cs") for c in value):
            continue
        normalized = unicodedata.normalize("NFKC", value)
        # Match the app's letter/decimal-digit criterion rather than Python's wider alnum.
        if not any(c.isalpha() or c.isdecimal() for c in normalized):
            continue
        found.setdefault(normalized.lower(), value)
        if len(found) >= limit:
            break
    return list(found.values())


def strings(obj, fields):
    for field in fields:
        value = obj.get(field)
        if isinstance(value, str):
            yield value
        elif isinstance(value, list):
            yield from value


def author_ids(obj):
    values = obj.get("authors")
    if not isinstance(values, list):
        return []
    keys = {}
    for entry in values:
        if not isinstance(entry, dict):
            continue
        author = entry.get("author", entry)
        key = parse_id(author.get("key"), AUTHOR) if isinstance(author, dict) else None
        if key is not None:
            keys[key] = None
            if len(keys) >= MAX_AUTHORS:
                break
    return list(keys)


def dump_records(path, kind, wanted, stats):
    prefix, pattern = {
        "works": (b"/type/work\t", WORK),
        "authors": (b"/type/author\t", AUTHOR),
    }[kind]
    for raw in lines(path, stats, kind):
        if not raw.startswith(prefix):
            continue
        end_key = raw.find(b"\t", len(prefix))
        if end_key < 0:
            stats[kind + "_malformed"] += 1
            continue
        key = parse_id(raw[len(prefix):end_key], pattern)
        if key is None or key not in wanted:
            continue
        tail = raw[end_key + 1:].split(b"\t", 2)
        try:
            revision = int(tail[0])
            obj = json.loads(tail[2])
        except (ValueError, IndexError, RecursionError):
            stats[kind + "_malformed"] += 1
            continue
        if isinstance(obj, dict) and 0 <= revision < (1 << 63):
            yield key, revision, obj
        else:
            stats[kind + "_malformed"] += 1


def stage_ratings(db, path, stats):
    rated = Membership()
    batch = {}
    sql = """INSERT INTO rating(id, stars, votes) VALUES(?, ?, ?)
             ON CONFLICT(id) DO UPDATE SET
                stars=stars+excluded.stars, votes=votes+excluded.votes"""

    def flush():
        db.executemany(sql, ((i, stars, votes) for i, (stars, votes) in batch.items()))
        db.commit()
        batch.clear()

    for raw in lines(path, stats, "ratings"):
        fields = raw.rstrip(b"\r\n").split(b"\t", 3)
        if len(fields) < 3:
            stats["invalid_votes"] += 1
            continue
        key = parse_id(fields[0], WORK)
        score = fields[2]
        if key is None or len(score) != 1 or not b"1" <= score <= b"5":
            stats["invalid_votes"] += 1
            continue
        votes = batch.setdefault(key, [0, 0])
        votes[0] += score[0] - ord("0")
        votes[1] += 1
        rated.add(key)
        stats["valid_votes"] += 1
        if len(batch) >= BATCH:
            flush()
    flush()
    stats["rated_works"] = db.execute("SELECT COUNT(*) FROM rating").fetchone()[0]
    if not stats["rated_works"]:
        raise ValueError("the ratings file contains no valid 1–5 star work ratings")
    return rated


def stage_works(db, path, rated, stats):
    wanted_authors = Membership()
    matches = 0
    for key, revision, obj in dump_records(path, "works", rated, stats):
        titles = labels(strings(obj, (
            "title", "original_title", "other_titles", "alternate_titles", "translated_titles",
        )), MAX_TITLES)
        ids = author_ids(obj)
        updated = db.execute(
            """UPDATE rating SET revision=?, titles=?, authors=?
               WHERE id=? AND (revision IS NULL OR revision < ?)""",
            (revision, json.dumps(titles, ensure_ascii=False), json.dumps(ids), key, revision),
        ).rowcount
        if not updated:
            continue
        for author in ids:
            wanted_authors.add(author)
        db.executemany("INSERT OR IGNORE INTO author(id) VALUES(?)", ((i,) for i in ids))
        matches += 1
        if matches % BATCH == 0:
            db.commit()
    db.commit()
    stats["rated_works_with_work_record"] = db.execute(
        "SELECT COUNT(*) FROM rating WHERE revision IS NOT NULL"
    ).fetchone()[0]
    stats["referenced_authors"] = db.execute("SELECT COUNT(*) FROM author").fetchone()[0]
    return wanted_authors


def stage_authors(db, path, wanted, stats):
    matches = 0
    for key, revision, obj in dump_records(path, "authors", wanted, stats):
        primary = labels(strings(obj, ("name", "personal_name", "fuller_name")), MAX_AUTHOR_LABELS)
        aliases = labels(strings(obj, ("alternate_names",)), MAX_AUTHOR_LABELS)
        updated = db.execute(
            """UPDATE author SET revision=?, primary_names=?, aliases=?
               WHERE id=? AND (revision IS NULL OR revision < ?)""",
            (revision, json.dumps(primary, ensure_ascii=False),
             json.dumps(aliases, ensure_ascii=False), key, revision),
        ).rowcount
        matches += updated
        if updated and matches % BATCH == 0:
            db.commit()
    db.commit()
    stats["referenced_authors_with_record"] = db.execute(
        "SELECT COUNT(*) FROM author WHERE revision IS NOT NULL"
    ).fetchone()[0]


@contextmanager
def atomic_output(path):
    dest = Path(path)
    with tempfile.NamedTemporaryFile(dir=dest.parent, prefix=f".{dest.name}.",
                                     suffix=".tmp", delete=False) as temporary:
        temp_path = Path(temporary.name)
        try:
            yield temporary
            temporary.close()
            temp_path.replace(dest)
        finally:
            temp_path.unlink(missing_ok=True)


def write_pack(db, output, snapshot, stats):
    def line(obj):
        return (json.dumps(obj, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")

    units_written = 0
    with atomic_output(output) as raw:
        with gzip.GzipFile(fileobj=raw, mode="wb", filename="", mtime=0, compresslevel=6) as pack:
            pack.write(line({"booktorOpenLibraryRatings": 1, "snapshot": snapshot}))
            for key, stars, votes, titles_json, authors_json in db.execute(
                """SELECT id, stars, votes, titles, authors FROM rating
                   WHERE revision IS NOT NULL ORDER BY id"""
            ):
                if not (0 < votes <= MAX_WORK_VOTES and votes <= stars <= 5 * votes):
                    raise ValueError(f"inconsistent rating aggregates on OL{key}W")
                titles = json.loads(titles_json)
                if not titles:
                    stats["rated_works_without_usable_titles"] += 1
                    continue

                authors = json.loads(authors_json)
                author_rows = {}
                if authors:
                    placeholders = ",".join("?" for _ in authors)
                    author_rows = {
                        i: (json.loads(names_json), json.loads(aliases_json))
                        for i, names_json, aliases_json in db.execute(
                            f"""SELECT id, primary_names, aliases FROM author
                                WHERE revision IS NOT NULL AND id IN ({placeholders})""",
                            authors,
                        )
                    }
                # Prioritize each co-author's canonical label over alternate names.
                primary_names = []
                alias_names = []
                for author in authors:
                    primary, aliases = author_rows.get(author, ([], []))
                    primary_names.extend(primary[:1] or aliases[:1])
                    alias_names.extend(primary[1:])
                    alias_names.extend(aliases)
                names = labels(primary_names + alias_names, MAX_AUTHOR_LABELS)
                if not names:
                    stats["rated_works_without_usable_authors"] += 1
                    continue
                text = json.dumps([f"OL{key}W", stars, votes, titles, names],
                                  ensure_ascii=False, separators=(",", ":"))
                units = len(text.encode("utf-16-le")) // 2
                units_written += units
                if (units > MAX_PACK_LINE_UTF16 or units_written > MAX_PACK_UTF16
                        or stats["emitted_works"] >= MAX_PACK_ROWS):
                    raise ValueError("pack exceeds the Android import limits")
                pack.write((text + "\n").encode("utf-8"))
                stats["emitted_works"] += 1
                stats["emitted_votes"] += votes
            if not stats["emitted_works"]:
                raise ValueError("no rated works with usable title and author names were found")


def build(ratings, works, authors, snapshot, output, scratch_dir=None):
    if date.fromisoformat(snapshot).isoformat() != snapshot:
        raise ValueError("snapshot must be YYYY-MM-DD")
    input_paths = {Path(path).resolve() for path in (ratings, works, authors)}
    if len(input_paths) != 3 or Path(output).resolve() in input_paths:
        raise ValueError("input paths must be distinct and cannot be overwritten")
    stats = Counter({name: 0 for name in (
        "ratings_rows", "ratings_oversized", "invalid_votes", "valid_votes",
        "rated_works", "works_rows", "works_oversized", "works_malformed",
        "rated_works_with_work_record", "rated_works_without_usable_titles",
        "rated_works_without_usable_authors", "authors_rows", "authors_oversized",
        "authors_malformed", "referenced_authors", "referenced_authors_with_record",
        "emitted_works", "emitted_votes",
    )})
    with tempfile.TemporaryDirectory(dir=scratch_dir, prefix="booktor-ol-ratings-") as scratch:
        db = sqlite3.connect(Path(scratch) / "staging.sqlite3")
        try:
            db.executescript("""
                PRAGMA journal_mode=OFF;
                PRAGMA synchronous=OFF;
                PRAGMA temp_store=FILE;
                PRAGMA cache_size=-16384;
                CREATE TABLE rating(
                    id INTEGER PRIMARY KEY, stars INTEGER NOT NULL, votes INTEGER NOT NULL,
                    revision INTEGER, titles TEXT, authors TEXT
                );
                CREATE TABLE author(
                    id INTEGER PRIMARY KEY, revision INTEGER, primary_names TEXT, aliases TEXT
                );
            """)
            rated = stage_ratings(db, ratings, stats)
            needed = stage_works(db, works, rated, stats)
            del rated
            stage_authors(db, authors, needed, stats)
            write_pack(db, output, snapshot, stats)
        finally:
            db.close()
    stats["rated_works_without_work_record"] = stats["rated_works"] - stats["rated_works_with_work_record"]
    return {
        "snapshot": snapshot,
        **stats,
        "work_coverage_percent": round(100 * stats["emitted_works"] / stats["rated_works"], 2),
        "vote_coverage_percent": round(100 * stats["emitted_votes"] / stats["valid_votes"], 2),
        "output_gzip_bytes": Path(output).stat().st_size,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ratings", required=True, type=Path, help="Official ratings dump (.gz)")
    parser.add_argument("--works", required=True, type=Path, help="Official works dump (.gz)")
    parser.add_argument("--authors", required=True, type=Path, help="Official authors dump (.gz)")
    parser.add_argument("--snapshot", required=True, help="Snapshot date (YYYY-MM-DD)")
    parser.add_argument("--output", required=True, type=Path, help="Destination gzip JSONL pack")
    parser.add_argument("--scratch-dir", type=Path, help="Parent for temporary SQLite staging")
    parser.add_argument("--report", type=Path, help="Optional JSON coverage report")
    args = parser.parse_args()
    try:
        if args.report and args.report.resolve() in {
            p.resolve() for p in (args.ratings, args.works, args.authors, args.output)
        }:
            raise ValueError("report cannot overwrite the pack or one of the input dumps")
        result = build(args.ratings, args.works, args.authors, args.snapshot, args.output, args.scratch_dir)
        report = json.dumps(result, indent=2, sort_keys=True) + "\n"
        if args.report:
            with atomic_output(args.report) as sink:
                sink.write(report.encode("utf-8"))
        print(report, end="")
    except (OSError, EOFError, ValueError, sqlite3.Error) as exc:
        print(f"Could not build the ratings pack: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
