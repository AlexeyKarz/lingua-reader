import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

from semantic_alignment import PassageAligner, normalize, token_windows


class Tokenizer:
    def encode(self, text, add_special_tokens=True, truncation=False):
        return list(text) + (['B', 'E'] if add_special_tokens else [])


class Model:
    tokenizer = Tokenizer()
    max_seq_length = 20
    calls = 0
    def get_sentence_embedding_dimension(self):
        return 3
    def encode(self, texts, **kwargs):
        self.calls += 1
        assert all(len(self.tokenizer.encode(t)) <= self.max_seq_length for t in texts)
        return np.asarray([[1., 0., 0.] for _ in texts])


class SemanticAlignmentTests(unittest.TestCase):
    def test_selective_greek_normalization_preserves_stress_and_display_input(self):
        original = 'Ὅπως αὔριο μοῦ café'
        self.assertEqual(normalize(original, 'el', 'polytonic-el-v1'), 'Όπως αύριο μού café')
        self.assertEqual(normalize('Πού είναι;', 'el', 'polytonic-el-v1'), 'Πού είναι;')
        self.assertEqual(normalize(original, 'en', 'polytonic-el-v1'), original)
        self.assertEqual(normalize(original, 'el', 'none'), original)

    def test_every_character_of_long_input_is_encoded_without_truncation(self):
        text = 'word ' * 25 + 'a' * 40
        windows = token_windows(text, Tokenizer(), 20)
        self.assertTrue(all(len(Tokenizer().encode(s)) <= 20 for s in windows))
        self.assertEqual(''.join(windows).replace(' ', ''), text.replace(' ', ''))

    def test_normalization_and_text_are_part_of_disk_cache_key(self):
        with tempfile.TemporaryDirectory() as directory:
            model = Model()
            plain = PassageAligner(model, directory)
            plain.encode(['αὔριο'], 'el')
            count = model.calls
            PassageAligner(model, directory).encode(['αὔριο'], 'el')
            self.assertEqual(model.calls, count)
            PassageAligner(model, directory, 'polytonic-el-v1').encode(['αὔριο'], 'el')
            self.assertEqual(len(list(Path(directory).glob('*.npy'))), 2)

    def test_punctuation_is_explicitly_unmatched_without_changing_original_ids(self):
        source = [{'id':1, 'text':'hello'}, {'id':2, 'text':'»'}]
        target = [{'id':3, 'text':'hello'}]
        result = PassageAligner(Model()).align(source, target, 'el', 'en')
        self.assertIn({'source':[2], 'target':[], 'score':None}, result['groups'])
        self.assertEqual(source[1]['text'], '»')

    def test_rejects_unbounded_passages(self):
        with self.assertRaises(ValueError):
            PassageAligner(Model()).align([{'id':i,'text':'x'} for i in range(161)], [{'id':500,'text':'x'}], 'en','el')

    def test_all_punctuation_passage_is_supported(self):
        result = PassageAligner(Model()).align([{'id':1,'text':'»'}], [{'id':2,'text':'!'}], 'el','en')
        self.assertEqual(len(result['groups']), 2)

    def test_book_refuses_large_ambiguous_region_instead_of_forcing_matches(self):
        source = [{'id':i,'text':'Repeated sentence'} for i in range(161)]
        target = [{'id':i+1000,'text':'Repeated sentence'} for i in range(161)]
        with self.assertRaisesRegex(ValueError, 'Insufficient reliable anchors'):
            PassageAligner(Model()).align_book(source,target,'en','el')

    def test_book_uses_monotonic_anchors_with_bounded_memory(self):
        engine = PassageAligner(Model())
        texts = ['Meaningful sentence number ' + str(i) for i in range(170)]
        vectors = {text: np.eye(170)[i] for i,text in enumerate(texts)}
        engine.encode = lambda values, lang: {text:vectors[text] for text in values}
        source = [{'id':i+1,'text':text} for i,text in enumerate(texts)]
        target = [{'id':i+1001,'text':text} for i,text in enumerate(texts)]
        result = engine.align_book(source,target,'en','el')
        self.assertEqual(result['version'],'semantic-book-v1')
        self.assertEqual(len(result['groups']),170)
        self.assertTrue(all(g['target'] == [g['source'][0]+1000] for g in result['groups']))


if __name__ == '__main__':
    unittest.main()
