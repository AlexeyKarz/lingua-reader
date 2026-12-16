import unittest
from unittest.mock import Mock

import numpy as np

from repair_alignment_preview import anchored_repair


class AnchorRepairTests(unittest.TestCase):
    def test_preserves_reliable_anchors_and_only_repairs_between_them(self):
        source = [{'id': i+1, 'text': 'Meaningful source sentence ' + str(i)} for i in range(3)]
        target = [{'id': i+11, 'text': 'Meaningful target sentence ' + str(i)} for i in range(3)]
        vectors = {s['text']: np.eye(3)[i] for side in (source, target) for i, s in enumerate(side)}
        engine = Mock()
        engine.encode.side_effect = lambda texts, lang: {text: vectors[text] for text in texts}
        engine.align.return_value = {'groups': [{'source': [2], 'target': [12], 'score': .9}]}
        groups, details = anchored_repair(source, target, [(1, 11, 1.), (3, 13, 1.)], engine, 'en', 'el')
        self.assertEqual(details, {'anchors': 2, 'unchanged_large_regions': 0})
        engine.align.assert_called_once_with(source[1:2], target[1:2], 'en', 'el')
        self.assertEqual([(g['source'], g['target']) for g in groups], [([1], [11]), ([2], [12]), ([3], [13])])

    def test_large_ambiguous_region_keeps_existing_links(self):
        source = [{'id': i+1, 'text': 'Repeated ambiguous sentence'} for i in range(161)]
        target = [{'id': i+1001, 'text': 'Repeated ambiguous sentence'} for i in range(161)]
        engine = Mock()
        engine.encode.return_value = {'Repeated ambiguous sentence': np.array([1., 0.])}
        groups, details = anchored_repair(source, target, [(1, 1001, .8)], engine, 'en', 'el')
        self.assertEqual(details, {'anchors': 0, 'unchanged_large_regions': 1})
        engine.align.assert_not_called()
        self.assertIn({'source': [1], 'target': [1001], 'score': None}, groups)
        self.assertEqual(sum(len(g['source']) for g in groups), 161)
        self.assertEqual(sum(len(g['target']) for g in groups), 161)
