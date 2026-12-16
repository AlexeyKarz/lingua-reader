import unittest

import numpy as np

from alignment_experiment import components, group_align, spans, stats, text_spans, unit


def fixtures(source_vectors, target_vectors):
    source = [{'id': i+1, 'text': f's{i}'} for i in range(len(source_vectors))]
    target = [{'id': i+101, 'text': f't{i}'} for i in range(len(target_vectors))]
    vectors = {str(s['id']): v for side, matrix in ((source, source_vectors), (target, target_vectors))
               for s, v in zip(side, matrix)}
    return source, target, spans(source, vectors), spans(target, vectors)


class AlignmentExperimentTest(unittest.TestCase):
    def test_one_to_three(self):
        groups = group_align(*fixtures([[1, 1, 1]], np.eye(3)))
        self.assertEqual([(g['source'], g['target']) for g in groups], [([1], [101, 102, 103])])

    def test_three_to_one(self):
        groups = group_align(*fixtures(np.eye(3), [[1, 1, 1]]))
        self.assertEqual([(g['source'], g['target']) for g in groups], [([1, 2, 3], [101])])

    def test_conservative_scoring_supports_one_to_three(self):
        groups = group_align(*fixtures([[1, 1, 1]], np.eye(3)), conservative=True,
                             threshold=.35, merge_penalty=.2, gap_penalty=.4)
        self.assertEqual([(g['source'], g['target']) for g in groups], [([1], [101, 102, 103])])

    def test_conservative_scoring_preserves_good_separate_matches(self):
        groups = group_align(*fixtures(np.eye(3), np.eye(3)), conservative=True,
                             threshold=.35, merge_penalty=.2, gap_penalty=.4)
        self.assertEqual([(g['source'], g['target']) for g in groups],
                         [([1], [101]), ([2], [102]), ([3], [103])])

    def test_good_one_to_one_not_merged(self):
        groups = group_align(*fixtures(np.eye(3), np.eye(3)))
        self.assertEqual([len(g['source']) for g in groups], [1, 1, 1])
        self.assertEqual([len(g['target']) for g in groups], [1, 1, 1])

    def test_unrelated_content_is_skipped(self):
        groups = group_align(*fixtures([[1, 0]], [[0, 1]]))
        self.assertTrue(all(not g['source'] or not g['target'] for g in groups))
        self.assertEqual(stats(groups)['unmatched_source'], 1)
        self.assertEqual(stats(groups)['unmatched_target'], 1)

    def test_all_segments_consumed_once_in_order(self):
        rng = np.random.default_rng(42)
        args = fixtures(rng.normal(size=(11, 6)), rng.normal(size=(13, 6)))
        groups = group_align(*args)
        self.assertEqual([i for g in groups for i in g['source']], list(range(1, 12)))
        self.assertEqual([i for g in groups for i in g['target']], list(range(101, 114)))
        self.assertTrue(all(len(g['source']) + len(g['target']) <= 5 for g in groups))

    def test_components_retain_gaps_and_merge_linked_nodes(self):
        source, target, *_ = fixtures(np.eye(3), np.eye(3))
        groups = components([(1, 101), (1, 102)], source, target)
        self.assertIn({'source': [1], 'target': [101, 102], 'score': None}, groups)
        self.assertEqual(stats(groups)['unmatched_source'], 2)
        self.assertEqual(stats(groups)['unmatched_target'], 1)

    def test_long_spans_do_not_get_silently_truncated(self):
        class FakeTokenizer:
            def encode(self, *args, **kwargs):
                return list(range(129))
        class FakeModel:
            tokenizer = FakeTokenizer()
            max_seq_length = 128
            def encode(self, *args, **kwargs):
                raise AssertionError('Long spans must use pooled fallback')
        source, _, pooled, _ = fixtures(np.eye(3), np.eye(3))
        result, fallback_count = text_spans(source, pooled, FakeModel(), {})
        self.assertEqual(fallback_count, 3)
        for key in pooled:
            np.testing.assert_array_equal(result[key], pooled[key])

    def test_unit_zero_vector_is_finite(self):
        self.assertTrue(np.all(np.isfinite(unit(np.zeros(4)))))


if __name__ == '__main__':
    unittest.main()
