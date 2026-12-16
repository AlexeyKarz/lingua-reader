#!/usr/bin/env python3
"""Reproducible, offline regression analysis. Fresh outputs only; no DB or paid API calls."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import time

import numpy as np
from align_sentences_dp import dp_align
from alignment_experiment import components, load_model, text_fingerprint, render, stats
from conservative_repair import conservative_repair, conservative_book_repair, pair_set, VERSION
from semantic_alignment import PassageAligner


def evaluate(groups, labels, source, target, baseline):
    predicted=pair_set(groups)
    covered={s for g in groups for s in g['source']}
    actual={s['id']:set() for s in source}
    for s,t in predicted: actual[s].add(t)
    stored={s['id']:set() for s in source}
    for s,t in pair_set(baseline): stored[s].add(t)
    rows=[]
    for left,right in labels:
        gold={target[i]['id'] for i in right}
        for i in left:
            sid=source[i]['id']; guess=actual[sid]
            if sid not in covered: raise ValueError('Reviewed source outside evaluated windows')
            reason=('correct' if guess==gold else 'matched_debris_or_expected_gap' if not gold else
                    'missing_match' if not guess else 'over_grouping' if gold<guess else
                    'under_grouping' if guess<gold else 'wrong_or_shifted_match')
            rows.append({'source_index':i,'source_id':sid,'expected':sorted(gold),'actual':sorted(guess),
                         'correct':guess==gold,'stored_correct':stored[sid]==gold,'category':reason})
    return {'correct':sum(r['correct'] for r in rows),'total':len(rows),
            'fixed':sum(r['correct'] and not r['stored_correct'] for r in rows),
            'regressed':sum(not r['correct'] and r['stored_correct'] for r in rows),
            'categories':dict(Counter(r['category'] for r in rows)),'rows':rows}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--dataset',required=True);parser.add_argument('--spec',required=True)
    parser.add_argument('--book',required=True);parser.add_argument('--out',required=True)
    parser.add_argument('--cache',default='python-embed/.model-cache/alignment-v1')
    parser.add_argument('--whole-book',action='store_true')
    parser.add_argument('--conservative-book',action='store_true',help='Exploratory stored-anchor + guarded DP full-book check')
    parser.add_argument('--holdout',help='Additional labels frozen before evaluating this candidate')
    args=parser.parse_args(); out=Path(args.out)
    code_hashes={name:hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
                 for name in ('conservative_repair.py','semantic_alignment.py','ingestion_quality_experiment.py',
                              'repair_alignment_preview.py','alignment_experiment.py','align_sentences_dp.py')}
    if out.exists(): raise ValueError('Choose a fresh output directory')
    data=json.loads((Path(args.dataset)/'snapshot.json').read_text())
    spec=json.loads(Path(args.spec).read_text())['books'][args.book]
    if args.holdout:
        extra=json.loads(Path(args.holdout).read_text())['books'][args.book]
        spec['windows'].extend(extra['windows']);spec['heldout_labels']=extra['heldout_labels']
    if text_fingerprint(data)!=spec['text_sha256'] or [e['id'] for e in data['editions']]!=spec['editions']:
        raise ValueError('Snapshot does not match labels')
    out.mkdir(parents=True)
    model=load_model(); langs=[e['lang'] for e in data['editions']]
    engines={mode:PassageAligner(model,args.cache,mode) for mode in ('none','polytonic-el-v1')}
    results=[]; merged={}; all_source,all_target=data['sentences']
    for window in spec['windows']:
        source,target=[side[slice(*window[key])] for side,key in zip(data['sentences'],('source','target'))]
        ids=[{s['id'] for s in side} for side in (source,target)]
        existing=[(s,t,score) for s,t,_,score in data['existing'] if s in ids[0] and t in ids[1]]
        methods={'stored':components(existing,source,target)}; decisions={}
        for mode,engine in engines.items():
            vectors=[engine.encode([s['text'] for s in side],lang) for side,lang in zip((source,target),langs)]
            matrices=[np.asarray([vec[s['text']] for s in side]) for vec,side in zip(vectors,(source,target))]
            pairs=dp_align([s['id'] for s in source],matrices[0],[s['id'] for s in target],matrices[1])
            methods['dp_'+mode]=components([p for p in pairs if p[2]>=.35],source,target)
            methods['grouped_'+mode]=engine.align(source,target,*langs)['groups']
            for kind in ('dp','grouped'):
                name='guarded_'+kind+'_'+mode
                methods[name],decisions[name]=conservative_repair(source,target,existing,methods[kind+'_'+mode],engine,*langs)
        for name,groups in methods.items(): merged.setdefault(name,[]).extend(groups)
        results.append({'window':window,'sentences':[source,target],'methods':methods,'decisions':decisions,
                        'stats':{name:stats(groups) for name,groups in methods.items()}})
        print(window['name'],flush=True)
    if args.whole_book:
        for mode,engine in engines.items():
            start=time.monotonic()
            result=engine.align_book(all_source,all_target,*langs)
            merged['whole_book_'+mode]=result['groups']
            print('whole_book',mode,round(time.monotonic()-start,1),'seconds',flush=True)
            (out/('whole-book-'+mode+'.json')).write_text(json.dumps(result,ensure_ascii=False))
    if args.conservative_book:
        engine=engines['polytonic-el-v1'];start=time.monotonic()
        existing=[(s,t,score) for s,t,_,score in data['existing']]
        groups,details=conservative_book_repair(all_source,all_target,existing,engine,*langs)
        merged['conservative_book_polytonic-el-v1']=groups
        (out/'conservative-book.json').write_text(json.dumps({'groups':groups,'details':details},ensure_ascii=False))
        print('conservative_book',round(time.monotonic()-start,1),'seconds',flush=True)
    scores={}
    for split in ('labels','validation_labels','heldout_labels'):
        if split not in spec: continue
        scores[split]={name:evaluate(groups,spec[split],all_source,all_target,merged['stored']) for name,groups in merged.items()}
    for name,value in [('results',results),('evaluation',scores)]:
        (out/(name+'.json')).write_text(json.dumps(value,ensure_ascii=False,indent=2))
    render(out,results)
    metadata={'candidate':VERSION,'spec_sha256':hashlib.sha256(Path(args.spec).read_bytes()).hexdigest(),
              'holdout_sha256':hashlib.sha256(Path(args.holdout).read_bytes()).hexdigest() if args.holdout else None,
              'code_sha256':code_hashes,'embedding_identity':engines['none'].identity,'numpy':np.__version__}
    (out/'run.json').write_text(json.dumps(metadata,indent=2))
    print(json.dumps({split:{name:{k:v for k,v in m.items() if k!='rows'} for name,m in methods.items()} for split,methods in scores.items()},indent=2))


if __name__=='__main__': main()
