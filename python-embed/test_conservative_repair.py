import unittest
from unittest.mock import Mock
import numpy as np
from conservative_repair import conservative_repair, pair_set
from ingestion_quality_experiment import evaluate


class ConservativeRepairTests(unittest.TestCase):
    def setUp(self):
        self.source=[{'id':1,'text':'one'},{'id':2,'text':'two'}]
        self.target=[{'id':11,'text':'uno'},{'id':12,'text':'dos'}]
        self.engine=Mock()
        vectors={'one':np.array([1.,0.]),'uno':np.array([1.,0.]),
                 'two':np.array([0.,1.]),'dos':np.array([0.,1.]),
                 'one two':np.array([2**-.5,2**-.5]),'uno dos':np.array([2**-.5,2**-.5])}
        self.engine.encode.side_effect=lambda texts,lang:{t:vectors[t] for t in texts}

    def test_does_not_swallow_good_links_into_a_larger_high_scoring_group(self):
        existing=[(1,11,1.),(2,12,1.)]
        groups,decisions=conservative_repair(self.source,self.target,existing,
                [{'source':[1,2],'target':[11,12],'score':1.}],self.engine,'en','es')
        self.assertEqual(pair_set(groups),{(1,11),(2,12)})
        self.assertEqual(decisions[0]['decision'],'protect_existing_match')

    def test_repairs_weak_crossed_links_as_one_complete_region(self):
        groups,decisions=conservative_repair(self.source,self.target,[(1,12,.1),(2,11,.1)],
                [{'source':[1],'target':[11],'score':1.},{'source':[2],'target':[12],'score':1.}],self.engine,'en','es')
        self.assertEqual(pair_set(groups),{(1,11),(2,12)})
        self.assertEqual(decisions[0]['decision'],'accepted')

    def test_preserves_unmatched_segments_and_does_not_invent_coverage(self):
        groups,_=conservative_repair(self.source,self.target,[],
                [{'source':[1],'target':[11],'score':1.},{'source':[2],'target':[],'score':None},
                 {'source':[],'target':[12],'score':None}],self.engine,'en','es')
        self.assertEqual(pair_set(groups),{(1,11)})
        self.assertEqual(sum(len(g['source']) for g in groups),2)
        self.assertEqual(sum(len(g['target']) for g in groups),2)

    def test_evaluation_reports_regressions_even_when_total_accuracy_is_unchanged(self):
        old=[{'source':[1],'target':[11]},{'source':[2],'target':[]}]
        new=[{'source':[1],'target':[]},{'source':[2],'target':[12]}]
        report=evaluate(new,[([0],[0]),([1],[1])],self.source,self.target,old)
        self.assertEqual((report['correct'],report['fixed'],report['regressed']),(1,1,1))

    def test_evaluation_refuses_uncovered_labels(self):
        with self.assertRaisesRegex(ValueError,'outside evaluated'):
            evaluate([], [([0],[0])],self.source,self.target,[])
