"""Builds Quire's offline dictionary from a WordNet 3.0 dict directory.

Usage: build_dictionary.py WORDNET_DICT_DIR OUTPUT_DB

Only single-token lemmas are kept because the reader looks up one word at a time.
"""

import os
import re
import sqlite3
import sys
import zlib

POS = {"noun": "n", "verb": "v", "adj": "a", "adv": "r"}
SINGLE = re.compile(r"^[a-z0-9.']+$")


def lines(path):
    with open(path, encoding="latin-1") as f:
        for line in f:
            if not line.startswith("  "):
                yield line.rstrip("\n")


def parse_gloss(gloss):
    parts = gloss.strip().split('; "')
    definition = parts[0].strip().rstrip(";").strip()
    examples = [p.strip().rstrip(";").strip().strip('"').strip() for p in parts[1:]]
    # The sheet shows one example per sense.
    return definition, next((e for e in examples if e), "")


def main(src, out):
    files = [os.path.join(src, f"{k}.{p}") for p in POS for k in ("index", "data")]
    files += [os.path.join(src, f"{p}.exc") for p in POS]
    version = zlib.crc32(open(__file__, "rb").read())
    for path in files:
        version = zlib.crc32(open(path, "rb").read(), version)

    senses = []  # (word, pos, rank, (pos, offset))
    for name, pos in POS.items():
        for line in lines(os.path.join(src, f"index.{name}")):
            fields = line.split()
            word = fields[0]
            if not SINGLE.match(word):
                continue
            synset_cnt = int(fields[2])
            for rank, offset in enumerate(fields[-synset_cnt:]):
                senses.append((word, pos, rank, (pos, int(offset))))

    wanted = {key for *_, key in senses}
    synsets = {}
    for name, pos in POS.items():
        for line in lines(os.path.join(src, f"data.{name}")):
            head, _, gloss = line.partition(" | ")
            fields = head.split()
            key = (pos, int(fields[0]))
            if key not in wanted:
                continue
            count = int(fields[3], 16)
            lemmas = [re.sub(r"\(\w+\)$", "", w).replace("_", " ") for w in fields[4 : 4 + count * 2 : 2]]
            synsets[key] = (*parse_gloss(gloss), ", ".join(dict.fromkeys(lemmas)))

    ids = {key: i for i, key in enumerate(sorted(synsets), 1)}
    known = {(word, pos) for word, pos, *_ in senses}
    exceptions = set()
    for name, pos in POS.items():
        for line in lines(os.path.join(src, f"{name}.exc")):
            form, *lemmas = line.split()
            if SINGLE.match(form):
                exceptions.update((form, pos, lemma) for lemma in lemmas if lemma != form and (lemma, pos) in known)

    if os.path.exists(out):
        os.remove(out)
    db = sqlite3.connect(out)
    db.executescript(
        f"""
        PRAGMA page_size = 4096;
        PRAGMA user_version = {version & 0x7FFFFFFF};
        CREATE TABLE synsets (id INTEGER PRIMARY KEY, definition TEXT NOT NULL, example TEXT NOT NULL, synonyms TEXT NOT NULL);
        CREATE TABLE words (word TEXT NOT NULL, pos TEXT NOT NULL, rank INTEGER NOT NULL, synset INTEGER NOT NULL,
            PRIMARY KEY (word, pos, rank)) WITHOUT ROWID;
        CREATE TABLE exceptions (form TEXT NOT NULL, pos TEXT NOT NULL, lemma TEXT NOT NULL,
            PRIMARY KEY (form, pos, lemma)) WITHOUT ROWID;
        """
    )
    db.executemany("INSERT INTO synsets VALUES (?, ?, ?, ?)", ((ids[k], *synsets[k]) for k in sorted(synsets)))
    db.executemany("INSERT INTO words VALUES (?, ?, ?, ?)", sorted((w, p, r, ids[k]) for w, p, r, k in senses))
    db.executemany("INSERT INTO exceptions VALUES (?, ?, ?)", sorted(exceptions))
    db.commit()
    db.execute("VACUUM")
    db.close()
    print(f"{len(known)} words, {len(senses)} senses, {len(synsets)} synsets, {len(exceptions)} exceptions")


if __name__ == "__main__":
    main(*sys.argv[1:])
