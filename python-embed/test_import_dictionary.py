import json
import os
import unittest
from unittest.mock import MagicMock
import psycopg

from import_dictionary import extract_entry, extract_pronunciations, enrich_pronunciations, upsert_entry, entry_key


class PronunciationTests(unittest.TestCase):
    @unittest.skipUnless(os.getenv('DICTIONARY_TEST_DATABASE_URL'), 'Requires isolated test PostgreSQL')
    def test_postgres_upsert_and_enrichment_preserve_meanings_and_merge_variants(self):
        with psycopg.connect(os.environ['DICTIONARY_TEST_DATABASE_URL']) as conn:
            conn.execute("""
                create temporary table dictionary_entry (
                    id bigserial primary key, entry_key text unique, source_lang text, target_lang text,
                    surface text, normalized text, lemma text, part_of_speech text, gender text,
                    base_surface text, base_normalized text, form_tags_json jsonb, definitions_json jsonb,
                    examples_json jsonb, translations_json jsonb, source_name text, source_url text,
                    pronunciations_json jsonb not null default '[]', last_accessed_at timestamp
                )
            """)
            original = {"word": "Hallo", "pos": "interj", "senses": [{"glosses": ["greeting"]}]}
            entry = extract_entry(original, 'de', 'en', 4)
            upsert_entry(conn, 'de', 'en', entry)
            before = conn.execute('select id, definitions_json, translations_json from dictionary_entry').fetchone()
            enriched = extract_entry({**original, 'sounds': [{'ipa': '[haˈloː]', 'tags': ['Germany']}]}, 'de', 'en', 4)
            self.assertEqual(enrich_pronunciations(conn, 'de', 'en', enriched), 1)
            self.assertEqual(enrich_pronunciations(conn, 'de', 'en', enriched), 1)
            second = {**enriched, 'pronunciations': [{'ipa': '/variant/', 'tags': ['regional'], 'form': ''}]}
            upsert_entry(conn, 'de', 'en', second)
            after = conn.execute('select id, definitions_json, translations_json, pronunciations_json from dictionary_entry').fetchone()
            self.assertEqual(after[:3], before)
            self.assertEqual(len(after[3]), 2)
            # A different sense, POS, or language must not receive this IPA.
            self.assertEqual(enrich_pronunciations(conn, 'de', 'en', {**enriched, 'definitions': ['different sense']}), 0)
            self.assertEqual(enrich_pronunciations(conn, 'de', 'en', {**enriched, 'part_of_speech': 'noun'}), 0)
            self.assertEqual(enrich_pronunciations(conn, 'el', 'en', enriched), 0)

    def test_variants_labels_and_non_ipa_sounds(self):
        values = extract_pronunciations({"sounds": [
            {"ipa": " [haˈloː] ", "tags": ["Germany"], "raw_tags": ["Germany", "standard"]},
            {"ipa": "[haˈloː]", "tags": ["Germany", "standard"]},
            {"ipa": "/other/", "form": "plural", "note": "regional"},
            {"audio": "test.ogg"}, {"rhymes": "oː"}, {"ipa": 42}, {"ipa": " "}, None,
        ]})
        self.assertEqual(values, [
            {"ipa": "[haˈloː]", "tags": ["Germany", "standard"], "form": ""},
            {"ipa": "/other/", "tags": ["regional"], "form": "plural"},
        ])
        self.assertEqual(extract_pronunciations({}), [])

    def test_pronunciation_does_not_change_entry_identity(self):
        original = {"word": "Hallo", "lang_code": "de", "pos": "interj", "senses": [{"glosses": ["greeting"]}]}
        before = extract_entry(original, "de", "en", 4)
        after = extract_entry({**original, "sounds": [{"ipa": "[haˈloː]"}]}, "de", "en", 4)
        self.assertEqual(entry_key("de", "en", before), entry_key("de", "en", after))
        self.assertEqual(before["pronunciations"], [])
        self.assertEqual(after["pronunciations"][0]["ipa"], "[haˈloː]")
        self.assertIsNone(extract_entry(original, "el", "en", 4))

    def test_ipa_only_entry_is_retained_and_sql_parameters_match(self):
        entry = extract_entry({"word": "λέξη", "sounds": [{"ipa": "ˈle.ksi"}]}, "el", "en", 4)
        conn = MagicMock()
        cursor = conn.cursor.return_value.__enter__.return_value
        upsert_entry(conn, "el", "en", entry)
        sql, params = cursor.execute.call_args.args
        self.assertEqual(sql.count('%s'), len(params))
        self.assertEqual(json.loads(params[-1]), entry["pronunciations"])

    def test_enrichment_only_updates_matching_existing_senses(self):
        conn = MagicMock()
        cursor = conn.cursor.return_value.__enter__.return_value
        cursor.rowcount = 1
        entry = extract_entry({"word": "λέξη", "sounds": [{"ipa": "ˈle.ksi"}]}, "el", "en", 4)
        self.assertEqual(enrich_pronunciations(conn, "el", "en", entry), 1)
        sql, params = cursor.execute.call_args.args
        self.assertEqual(sql.count('%s'), len(params))
        self.assertNotIn('insert into', sql)
        self.assertIn('definitions_json = %s::jsonb', sql)
        self.assertEqual(params[1:4], ('el', 'en', 'λέξη'))
        cursor.execute.reset_mock()
        self.assertEqual(enrich_pronunciations(conn, "el", "en", {**entry, "pronunciations": []}), 0)
        cursor.execute.assert_not_called()


if __name__ == '__main__':
    unittest.main()
