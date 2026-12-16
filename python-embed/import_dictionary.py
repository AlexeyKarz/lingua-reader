#!/usr/bin/env python3
import argparse
import gzip
import hashlib
import json
import os
import re
import sys
import unicodedata
from pathlib import Path
from typing import Optional

import psycopg
from dotenv import load_dotenv


SOURCE_NAME = "Wiktionary via Kaikki/Wiktextract"
SOURCE_URL = "https://kaikki.org/"
ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = Path(__file__).resolve().parent
GENDER_LABELS = {
    "m": "masculine",
    "masculine": "masculine",
    "f": "feminine",
    "feminine": "feminine",
    "n": "neuter",
    "neuter": "neuter",
    "c": "common",
    "common": "common",
}


def normalize_word(text: str) -> str:
    text = unicodedata.normalize("NFC", text or "").strip().casefold()
    while text and not unicodedata.category(text[0]).startswith("L"):
        text = text[1:]
    while text and not unicodedata.category(text[-1]).startswith("L"):
        text = text[:-1]
    return text


def tokenize(text: str) -> set[str]:
    words: set[str] = set()
    for raw in re.findall(r"[^\W\d_]+(?:['’.-][^\W\d_]+)?", text or "", flags=re.UNICODE):
        normalized = normalize_word(raw)
        if len(normalized) >= 2:
            words.add(normalized)
    return words


def default_database_url() -> Optional[str]:
    load_dotenv(ROOT / ".env")
    load_dotenv(SCRIPTS_DIR / ".env")

    dsn = os.getenv("DATABASE_URL") or os.getenv("MLR_DB_DSN")
    if dsn:
        return dsn

    host = os.getenv("MLR_DB_HOST")
    port = os.getenv("MLR_DB_PORT", "5432")
    name = os.getenv("MLR_DB_NAME")
    user = os.getenv("MLR_DB_USER")
    password = os.getenv("MLR_DB_PASS")
    if host and name and user:
        return f"postgresql://{user}:{password or ''}@{host}:{port}/{name}"
    return None


def load_book_terms(
    conn: psycopg.Connection,
    source_lang: str,
    work_title: Optional[str],
    source_edition_lang: Optional[str],
    body_only: bool,
) -> set[str]:
    terms: set[str] = set()
    edition_lang = source_edition_lang or source_lang
    clauses = [
        "e.lang = %s",
        "s.level = 'sentence'",
    ]
    params: list[object] = [edition_lang]
    if work_title:
        clauses.append("w.title = %s")
        params.append(work_title)
    if body_only:
        clauses.append("(e.body_start_segment_id is null or s.id >= e.body_start_segment_id)")

    sql = f"""
            select s.text
            from segment s
            join edition e on e.id = s.edition_id
            join work w on w.id = e.work_id
            where {' and '.join(clauses)}
            """
    with conn.cursor() as cur:
        cur.execute(sql, params)
        for (text,) in cur:
            terms.update(tokenize(text))
    return terms


def load_existing_terms(
    conn: psycopg.Connection,
    source_lang: str,
    target_lang: str,
    terms: Optional[set[str]],
) -> set[str]:
    if terms is not None and not terms:
        return set()

    params: list[object] = [source_lang, target_lang]
    terms_clause = ""
    if terms is not None:
        terms_clause = "and normalized = any(%s)"
        params.append(list(terms))

    with conn.cursor() as cur:
        cur.execute(
            f"""
            select distinct normalized
            from dictionary_entry
            where source_lang = %s
              and target_lang = %s
              {terms_clause}
            """,
            params,
        )
        return {row[0] for row in cur}


def as_string_list(values, limit: int) -> list[str]:
    result: list[str] = []
    if not values:
        return result
    for value in values:
        if isinstance(value, str):
            text = value.strip()
        elif isinstance(value, dict):
            text = str(value.get("text") or value.get("word") or value.get("english") or "").strip()
        else:
            text = ""
        if text and text not in result:
            result.append(text)
        if len(result) >= limit:
            break
    return result


def collect_gender_values(*values) -> list[str]:
    found: list[str] = []

    def add(value) -> None:
        if value is None:
            return
        if isinstance(value, str):
            parts = re.split(r"[,;/\s]+", value)
        elif isinstance(value, dict):
            parts = value.values()
        elif isinstance(value, (list, tuple, set)):
            parts = value
        else:
            parts = [value]

        for part in parts:
            if isinstance(part, (dict, list, tuple, set)):
                add(part)
                continue
            token = str(part).strip().lower()
            label = GENDER_LABELS.get(token)
            if label and label not in found:
                found.append(label)

    for value in values:
        add(value)
    return found


def collect_form_of(sense: dict) -> tuple[str, list[str]]:
    candidates = []
    for key in ("form_of", "alt_of", "inflection_of"):
        value = sense.get(key)
        if isinstance(value, list):
            candidates.extend(value)
        elif value:
            candidates.append(value)

    base = ""
    for candidate in candidates:
        if isinstance(candidate, dict):
            base = str(candidate.get("word") or candidate.get("text") or "").strip()
        else:
            base = str(candidate).strip()
        if base:
            break

    tags: list[str] = []
    for value in (sense.get("tags"), sense.get("raw_tags")):
        if isinstance(value, list):
            for tag in value:
                text = str(tag).strip()
                if text and text not in tags:
                    tags.append(text)
        elif isinstance(value, str):
            for tag in re.split(r"[,;/]+", value):
                text = tag.strip()
                if text and text not in tags:
                    tags.append(text)

    return base, tags


def entry_key(source_lang: str, target_lang: str, entry: dict) -> str:
    raw = "|".join(
        [
            source_lang,
            target_lang,
            entry["normalized"],
            entry["part_of_speech"],
            entry["lemma"],
            entry["base_normalized"],
            json.dumps(entry["definitions"], ensure_ascii=False, sort_keys=True),
            json.dumps(entry["translations"], ensure_ascii=False, sort_keys=True),
        ]
    )
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def extract_pronunciations(obj: dict) -> list[dict]:
    result: list[dict] = []
    sounds = obj.get("sounds")
    if not isinstance(sounds, list):
        return result
    for sound in sounds:
        if not isinstance(sound, dict) or not isinstance(sound.get("ipa"), str):
            continue
        ipa = sound["ipa"].strip()
        if not ipa:
            continue
        tags: list[str] = []
        for field in ("tags", "raw_tags"):
            values = sound.get(field)
            if isinstance(values, list):
                for value in values:
                    if isinstance(value, str) and value.strip() and value.strip() not in tags:
                        tags.append(value.strip())
        note = sound.get("note")
        if isinstance(note, str) and note.strip() and note.strip() not in tags:
            tags.append(note.strip())
        form = sound.get("form")
        value = {"ipa": ipa, "tags": tags, "form": form.strip() if isinstance(form, str) else ""}
        if value not in result:
            result.append(value)
    return result


def extract_entry(obj: dict, source_lang: str, target_lang: str, max_items: int) -> Optional[dict]:
    if not isinstance(obj, dict):
        return None
    word = str(obj.get("word") or "").strip()
    normalized = normalize_word(word)
    if not word or not normalized:
        return None

    lang_code = obj.get("lang_code")
    if lang_code and str(lang_code).lower() != source_lang:
        return None

    definitions: list[str] = []
    examples: list[str] = []
    translations: list[str] = []
    part_of_speech = str(obj.get("pos") or "").strip()
    lemma = str(obj.get("lemma") or "").strip()
    base_surface = ""
    form_tags: list[str] = []
    genders = collect_gender_values(
        obj.get("gender"),
        obj.get("genders"),
        obj.get("tags"),
        obj.get("raw_tags"),
    )

    for template in obj.get("head_templates") or []:
        if isinstance(template, dict):
            genders.extend(
                value for value in collect_gender_values(template.get("args"))
                if value not in genders
            )

    for sense in obj.get("senses") or []:
        if not isinstance(sense, dict):
            continue

        for gender in collect_gender_values(
            sense.get("gender"),
            sense.get("genders"),
            sense.get("tags"),
            sense.get("raw_tags"),
        ):
            if gender not in genders:
                genders.append(gender)

        base, tags = collect_form_of(sense)
        if base and not base_surface:
            base_surface = base
        for tag in tags:
            if tag not in form_tags:
                form_tags.append(tag)

        for definition in as_string_list(sense.get("glosses") or sense.get("raw_glosses"), max_items):
            if definition not in definitions:
                definitions.append(definition)
            if len(definitions) >= max_items:
                break

        for example in as_string_list(sense.get("examples"), max_items):
            if example not in examples:
                examples.append(example)
            if len(examples) >= max_items:
                break

        for tr in sense.get("translations") or []:
            if not isinstance(tr, dict):
                continue
            code = str(tr.get("code") or tr.get("lang_code") or "").lower()
            if code and code != target_lang:
                continue
            translated = str(tr.get("word") or "").strip()
            if translated and translated not in translations:
                translations.append(translated)
            if len(translations) >= max_items:
                break

    for tr in obj.get("translations") or []:
        if len(translations) >= max_items:
            break
        if not isinstance(tr, dict):
            continue
        code = str(tr.get("code") or tr.get("lang_code") or "").lower()
        if code and code != target_lang:
            continue
        translated = str(tr.get("word") or "").strip()
        if translated and translated not in translations:
            translations.append(translated)

    pronunciations = extract_pronunciations(obj)
    if not definitions and not translations and not examples and not pronunciations:
        return None

    return {
        "surface": word,
        "normalized": normalized,
        "lemma": lemma,
        "part_of_speech": part_of_speech,
        "gender": ", ".join(genders),
        "base_surface": base_surface,
        "base_normalized": normalize_word(base_surface),
        "form_tags": form_tags[:max_items],
        "definitions": definitions[:max_items],
        "examples": examples[:max_items],
        "translations": translations[:max_items],
        "pronunciations": pronunciations,
    }


def upsert_entry(conn: psycopg.Connection, source_lang: str, target_lang: str, entry: dict) -> None:
    with conn.cursor() as cur:
        cur.execute(
            """
            insert into dictionary_entry (
              entry_key, source_lang, target_lang, surface, normalized, lemma, part_of_speech, gender,
              base_surface, base_normalized, form_tags_json,
              definitions_json, examples_json, translations_json, source_name, source_url, pronunciations_json
            )
            values (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s::jsonb, %s::jsonb, %s::jsonb, %s::jsonb, %s, %s, %s::jsonb)
            on conflict (entry_key) do update set
              surface = excluded.surface,
              lemma = excluded.lemma,
              part_of_speech = excluded.part_of_speech,
              gender = excluded.gender,
              base_surface = excluded.base_surface,
              base_normalized = excluded.base_normalized,
              form_tags_json = excluded.form_tags_json,
              definitions_json = excluded.definitions_json,
              examples_json = excluded.examples_json,
              translations_json = excluded.translations_json,
              pronunciations_json = (select coalesce(jsonb_agg(distinct value), '[]'::jsonb)
                from jsonb_array_elements(dictionary_entry.pronunciations_json || excluded.pronunciations_json)),
              source_name = excluded.source_name,
              source_url = excluded.source_url,
              last_accessed_at = now()
            """,
            (
                entry_key(source_lang, target_lang, entry),
                source_lang,
                target_lang,
                entry["surface"],
                entry["normalized"],
                entry["lemma"],
                entry["part_of_speech"],
                entry["gender"],
                entry["base_surface"],
                entry["base_normalized"],
                json.dumps(entry["form_tags"], ensure_ascii=False),
                json.dumps(entry["definitions"], ensure_ascii=False),
                json.dumps(entry["examples"], ensure_ascii=False),
                json.dumps(entry["translations"], ensure_ascii=False),
                SOURCE_NAME,
                SOURCE_URL,
                json.dumps(entry.get("pronunciations", []), ensure_ascii=False),
            ),
        )


def enrich_pronunciations(conn: psycopg.Connection, source_lang: str, target_lang: str, entry: dict) -> int:
    """Update existing matching senses only; leave meanings, IDs and book data untouched."""
    if not entry["pronunciations"]:
        return 0
    with conn.cursor() as cur:
        cur.execute(
            """
            update dictionary_entry set pronunciations_json = (
                select coalesce(jsonb_agg(distinct value), '[]'::jsonb)
                from jsonb_array_elements(pronunciations_json || %s::jsonb)
            )
            where source_lang = %s and target_lang = %s and normalized = %s
              and coalesce(part_of_speech, '') = %s and coalesce(base_normalized, '') = %s
              and definitions_json = %s::jsonb and translations_json = %s::jsonb
            """,
            (json.dumps(entry["pronunciations"], ensure_ascii=False), source_lang, target_lang,
             entry["normalized"], entry["part_of_speech"], entry["base_normalized"],
             json.dumps(entry["definitions"], ensure_ascii=False), json.dumps(entry["translations"], ensure_ascii=False)),
        )
        return cur.rowcount


def import_matching_entries(
    conn: psycopg.Connection,
    jsonl_path: Path,
    source_lang: str,
    target_lang: str,
    terms: Optional[set[str]],
    max_items: int,
    limit: int,
    collect_bases: bool,
    skip_existing_terms: Optional[set[str]] = None,
    pronunciations_only: bool = False,
) -> tuple[int, int, set[str]]:
    imported = 0
    scanned = 0
    base_terms: set[str] = set()
    next_commit = 500
    opener = gzip.open if jsonl_path.suffix == ".gz" else open

    with opener(jsonl_path, "rt", encoding="utf-8") as fh:
        for line in fh:
            scanned += 1
            if not line.strip():
                continue
            try:
                obj = json.loads(line)
            except json.JSONDecodeError:
                continue

            entry = extract_entry(obj, source_lang, target_lang, max_items)
            if not entry:
                continue
            if terms is not None and entry["normalized"] not in terms:
                continue
            if skip_existing_terms is not None and entry["normalized"] in skip_existing_terms:
                continue

            if pronunciations_only:
                imported += enrich_pronunciations(conn, source_lang, target_lang, entry)
            else:
                upsert_entry(conn, source_lang, target_lang, entry)
                imported += 1
            if collect_bases and entry["base_normalized"]:
                base_terms.add(entry["base_normalized"])
            if imported >= next_commit:
                conn.commit()
                next_commit = imported + 500
                print(f"Processed {imported} entries after scanning {scanned} lines")
            if limit and imported >= limit:
                break

    conn.commit()
    return imported, scanned, base_terms


def main() -> int:
    parser = argparse.ArgumentParser(description="Import local dictionary entries from Kaikki/Wiktextract JSONL.")
    parser.add_argument("--jsonl", required=True, help="Path to a Kaikki/Wiktextract .jsonl file")
    parser.add_argument("--source", required=True, help="Dictionary source language code")
    parser.add_argument("--target", required=True, help="Dictionary target language code")
    parser.add_argument("--database-url", default=default_database_url(), help="PostgreSQL connection string")
    parser.add_argument("--work", default=None, help="Restrict book-term collection to this work title")
    parser.add_argument(
        "--source-edition-lang",
        default=None,
        help="Edition language to collect terms from. Defaults to --source.",
    )
    parser.add_argument(
        "--body-only",
        action="store_true",
        help="When an edition has body_start_segment_id set, collect only body sentences.",
    )
    parser.add_argument(
        "--missing-only",
        action="store_true",
        help="Skip normalized terms that already have dictionary entries for this source/target pair.",
    )
    parser.add_argument("--all-entries", action="store_true", help="Import all matching entries instead of only words found in books")
    parser.add_argument("--pronunciations-only", action="store_true",
                        help="Enrich existing matching dictionary senses with IPA only; do not insert entries or change meanings.")
    parser.add_argument("--max-items", type=int, default=4, help="Maximum definitions/examples/translations per word")
    parser.add_argument("--limit", type=int, default=0, help="Stop after importing this many entries; 0 means no limit")
    args = parser.parse_args()
    if args.pronunciations_only and args.missing_only:
        parser.error("--pronunciations-only cannot be combined with --missing-only (it updates existing entries)")

    args.source = args.source.strip().lower()
    args.target = args.target.strip().lower()
    if args.source_edition_lang:
        args.source_edition_lang = args.source_edition_lang.strip().lower()

    if args.max_items < 1:
        print("--max-items must be >= 1", file=sys.stderr)
        return 2
    if args.limit < 0:
        print("--limit must be >= 0", file=sys.stderr)
        return 2

    if not args.database_url:
        print("DATABASE_URL is required", file=sys.stderr)
        return 2

    jsonl_path = Path(args.jsonl)
    if not jsonl_path.exists():
        print(f"Dictionary file not found: {jsonl_path}", file=sys.stderr)
        return 2

    with psycopg.connect(args.database_url) as conn:
        allowed_terms: Optional[set[str]] = None
        skip_existing_terms: Optional[set[str]] = None
        if not args.all_entries:
            allowed_terms = load_book_terms(
                conn,
                args.source,
                args.work,
                args.source_edition_lang,
                args.body_only,
            )
            scope = f"work={args.work}" if args.work else "all works"
            edition_lang = args.source_edition_lang or args.source
            print(
                f"Loaded {len(allowed_terms)} unique {edition_lang} terms from {scope} "
                f"(body_only={str(args.body_only).lower()})"
            )

            if args.missing_only:
                existing_terms = load_existing_terms(conn, args.source, args.target, allowed_terms)
                before = len(allowed_terms)
                allowed_terms -= existing_terms
                print(
                    f"Skipped {before - len(allowed_terms)} terms already covered by "
                    f"{args.source}->{args.target} dictionary entries"
                )
                if not allowed_terms:
                    print("No missing book terms to import.")
                    return 0
        elif args.missing_only:
            skip_existing_terms = load_existing_terms(conn, args.source, args.target, None)
            print(f"Loaded {len(skip_existing_terms)} existing {args.source}->{args.target} terms to skip")

        imported, scanned, base_terms = import_matching_entries(
            conn,
            jsonl_path,
            args.source,
            args.target,
            allowed_terms,
            args.max_items,
            args.limit,
            collect_bases=not args.all_entries,
            skip_existing_terms=skip_existing_terms,
            pronunciations_only=args.pronunciations_only,
        )

        base_imported = 0
        if allowed_terms is not None:
            missing_base_terms = base_terms - allowed_terms
            if args.missing_only:
                existing_base_terms = load_existing_terms(conn, args.source, args.target, missing_base_terms)
                missing_base_terms -= existing_base_terms
            if missing_base_terms:
                print(f"Importing {len(missing_base_terms)} referenced base forms")
                base_imported, _, _ = import_matching_entries(
                    conn,
                    jsonl_path,
                    args.source,
                    args.target,
                    missing_base_terms,
                    args.max_items,
                    0,
                    collect_bases=False,
                    skip_existing_terms=None,
                    pronunciations_only=args.pronunciations_only,
                )

        action = "Enriched pronunciations for" if args.pronunciations_only else "Imported"
        print(
            f"Done. {action} {imported} book-term entries and {base_imported} referenced base entries "
            f"after scanning {scanned} lines from {jsonl_path}"
        )

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
