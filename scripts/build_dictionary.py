#!/usr/bin/env python3
"""
Builds compact offline SQLite dictionary packs (dict-pt.db.gz / dict-en.db.gz)
for Tinker PDF Reader from open Kaikki.org (Wiktionary) JSONL dumps.

Usage:
    python3 scripts/build_dictionary.py --lang pt --out dist/dict-pt.db.gz
    python3 scripts/build_dictionary.py --lang en --out dist/dict-en.db.gz

Then upload the generated .db.gz files to a GitHub Release tagged `dictionaries-v1`
so users can download them on demand from inside the app.
"""

import argparse
import gzip
import json
import os
import shutil
import sqlite3
import tempfile
import unicodedata
import urllib.request

# Native-language Wiktionary extracts from Kaikki.org:
# - PT uses ptwiktionary so all definitions, examples, and POS labels are in Portuguese!
# - EN uses English Wiktionary extract.
KAIKKI_URLS = {
    "pt": "https://kaikki.org/ptwiktionary/raw-wiktextract-data.jsonl.gz",
    "en": "https://kaikki.org/dictionary/English/kaikki.org-dictionary-English.jsonl.gz",
}

MAX_SENSES_PER_ENTRY = 5


def strip_accents(text: str) -> str:
    nfd = unicodedata.normalize("NFD", text)
    return "".join(ch for ch in nfd if unicodedata.category(ch) != "Mn")


def normalize_form(text: str) -> str:
    return text.strip().lower()


def is_valid_single_word(word: str) -> bool:
    if not word or " " in word or "." in word:
        return False
    if len(word) < 2 or len(word) > 40:
        return False
    return any(ch.isalpha() for ch in word)


def extract_phonetic(item: dict) -> str | None:
    for sound in item.get("sounds", []) or []:
        ipa = sound.get("ipa")
        if ipa and isinstance(ipa, str) and len(ipa) <= 64:
            return ipa.strip()
    return None


def is_form_of_sense(sense: dict) -> bool:
    tags = sense.get("tags") or []
    return "form-of" in tags or bool(sense.get("form_of"))


def extract_form_of_targets(item: dict) -> list[str]:
    targets = []
    for sense in item.get("senses", []) or []:
        for ref in sense.get("form_of", []) or []:
            w = ref.get("word") if isinstance(ref, dict) else None
            if w and isinstance(w, str):
                nw = normalize_form(w)
                if is_valid_single_word(nw):
                    targets.append(nw)
    return targets


def extract_senses(item: dict) -> list[dict]:
    senses = []
    seen = set()
    for sense in item.get("senses", []) or []:
        if is_form_of_sense(sense):
            continue
        glosses = sense.get("glosses") or []
        if not glosses:
            continue
        definition = " — ".join(g.strip() for g in glosses if isinstance(g, str) and g.strip())
        definition = definition.rstrip(":").strip()
        if len(definition) < 3 or definition in seen:
            continue
        seen.add(definition)

        example = None
        for ex in sense.get("examples", []) or []:
            ex_text = ex.get("text") if isinstance(ex, dict) else None
            if ex_text and isinstance(ex_text, str) and 8 <= len(ex_text.strip()) <= 160:
                example = ex_text.strip()
                break

        entry = {"def": definition}
        if example:
            entry["ex"] = example
        senses.append(entry)
        if len(senses) >= MAX_SENSES_PER_ENTRY:
            break
    return senses


def extract_pos(item: dict, lang: str) -> str | None:
    if lang == "pt":
        pos_title = item.get("pos_title")
        if isinstance(pos_title, str) and pos_title.strip():
            return pos_title.strip().lower()
    pos = item.get("pos")
    if isinstance(pos, str) and pos.strip():
        return pos.strip().lower()
    return None


def build_pack(lang: str, source_path: str, out_gz_path: str) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(out_gz_path)), exist_ok=True)
    db_path = out_gz_path[:-3] if out_gz_path.endswith(".gz") else f"{out_gz_path}.db"
    if os.path.exists(db_path):
        os.remove(db_path)

    conn = sqlite3.connect(db_path)
    cur = conn.cursor()
    cur.execute("PRAGMA journal_mode = OFF;")
    cur.execute("PRAGMA synchronous = OFF;")
    cur.execute(
        """
        CREATE TABLE entries (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            lemma TEXT NOT NULL,
            pos TEXT,
            phonetic TEXT,
            definitions TEXT NOT NULL
        )
        """
    )
    cur.execute(
        """
        CREATE TABLE forms (
            form TEXT NOT NULL,
            entry_id INTEGER NOT NULL
        )
        """
    )

    # norm_lemma -> (display_word, pos, phonetic, senses, forms_set)
    lemma_entries: dict[str, tuple[str, str | None, str | None, list[dict], set[str]]] = {}
    # inflected_form -> set of target norm_lemmas (resolved after reading all entries)
    pending_form_of: dict[str, set[str]] = {}

    opener = gzip.open if source_path.endswith(".gz") else open
    processed = 0
    with opener(source_path, "rt", encoding="utf-8", errors="ignore") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            processed += 1
            if processed % 100_000 == 0:
                print(
                    f"Processed {processed:,} lines "
                    f"({len(lemma_entries):,} lemmas, {len(pending_form_of):,} inflections)..."
                )

            try:
                item = json.loads(line)
            except json.JSONDecodeError:
                continue

            if item.get("lang_code") != lang:
                continue

            word = item.get("word")
            if not word or not isinstance(word, str):
                continue
            word_clean = word.strip()
            if not is_valid_single_word(word_clean):
                continue

            norm_word = normalize_form(word_clean)

            # Record form_of inflection links (e.g. "correram" -> "correr", "polaca" -> "polaco")
            for target_lemma in extract_form_of_targets(item):
                if target_lemma != norm_word:
                    pending_form_of.setdefault(norm_word, set()).add(target_lemma)

            senses = extract_senses(item)
            if not senses:
                continue

            pos = extract_pos(item, lang)
            phonetic = extract_phonetic(item)

            forms_set: set[str] = {norm_word, strip_accents(norm_word)}
            for form_obj in item.get("forms", []) or []:
                form_val = form_obj.get("form") if isinstance(form_obj, dict) else None
                if not form_val or not isinstance(form_val, str):
                    continue
                nf = normalize_form(form_val)
                if is_valid_single_word(nf):
                    forms_set.add(nf)
                    forms_set.add(strip_accents(nf))

            existing = lemma_entries.get(norm_word)
            if existing is None:
                lemma_entries[norm_word] = (word_clean, pos, phonetic, senses, forms_set)
            else:
                e_word, e_pos, e_phon, e_senses, e_forms = existing
                e_forms.update(forms_set)
                if len(e_senses) < MAX_SENSES_PER_ENTRY:
                    existing_defs = {s["def"] for s in e_senses}
                    for s in senses:
                        if s["def"] not in existing_defs and len(e_senses) < MAX_SENSES_PER_ENTRY:
                            e_senses.append(s)
                            existing_defs.add(s["def"])
                lemma_entries[norm_word] = (
                    e_word,
                    e_pos or pos,
                    e_phon or phonetic,
                    e_senses,
                    e_forms,
                )

    print(f"Writing {len(lemma_entries):,} entries to SQLite...")
    lemma_to_id: dict[str, int] = {}
    form_pairs: set[tuple[str, int]] = set()

    for norm_lemma, (word_clean, pos, phonetic, senses, forms_set) in lemma_entries.items():
        cur.execute(
            "INSERT INTO entries (lemma, pos, phonetic, definitions) VALUES (?, ?, ?, ?)",
            (word_clean.lower(), pos, phonetic, json.dumps(senses, ensure_ascii=False)),
        )
        entry_id = cur.lastrowid
        lemma_to_id[norm_lemma] = entry_id
        for form in forms_set:
            if form:
                form_pairs.add((form, entry_id))

    # Resolve form_of inflections -> base lemma entry_ids
    linked_inflections = 0
    for inflected_form, targets in pending_form_of.items():
        # Skip if the inflected form already has its own primary lemma entry
        if inflected_form in lemma_to_id:
            continue
        for target_lemma in targets:
            entry_id = lemma_to_id.get(target_lemma)
            if entry_id is not None:
                form_pairs.add((inflected_form, entry_id))
                form_pairs.add((strip_accents(inflected_form), entry_id))
                linked_inflections += 1
                break

    print(f"Indexing {len(form_pairs):,} forms ({linked_inflections:,} inflections linked)...")
    cur.executemany("INSERT INTO forms (form, entry_id) VALUES (?, ?)", form_pairs)
    cur.execute("CREATE INDEX idx_forms_form ON forms(form)")
    cur.execute("CREATE INDEX idx_entries_lemma ON entries(lemma)")
    conn.commit()
    cur.execute("VACUUM")
    conn.close()

    print(f"Compressing to {out_gz_path}...")
    with open(db_path, "rb") as src, gzip.open(out_gz_path, "wb", compresslevel=9) as dst:
        shutil.copyfileobj(src, dst)
    os.remove(db_path)

    size_mb = os.path.getsize(out_gz_path) / (1024 * 1024)
    print(f"Done! {out_gz_path} ({size_mb:.2f} MB)")


def main() -> None:
    parser = argparse.ArgumentParser(description="Build offline SQLite dictionary pack for Tinker.")
    parser.add_argument("--lang", required=True, choices=["pt", "en"], help="Language code")
    parser.add_argument("--input", default=None, help="Optional local Kaikki JSONL(.gz) file")
    parser.add_argument("--out", default=None, help="Output .db.gz path")
    args = parser.parse_args()

    out_path = args.out or f"dist/dict-{args.lang}.db.gz"
    if args.input:
        build_pack(args.lang, args.input, out_path)
    else:
        url = KAIKKI_URLS[args.lang]
        with tempfile.TemporaryDirectory() as tmpdir:
            local_gz = os.path.join(tmpdir, f"kaikki-{args.lang}.jsonl.gz")
            print(f"Downloading {url}...")
            urllib.request.urlretrieve(url, local_gz)
            build_pack(args.lang, local_gz, out_path)


if __name__ == "__main__":
    main()
