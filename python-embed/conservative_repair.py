"""Offline-only repair gate. Fixed v1 thresholds; no labels or DB access.

Prefer leaving an uncertain region unchanged over replacing an already-good match.
Scores are heuristics, not probabilities. This is intentionally NOT the worker default.
"""
import numpy as np
from contextlib import redirect_stdout
from io import StringIO
from alignment_experiment import components

VERSION = 'conservative-repair-v1'
PROTECT = .75
MIN_CANDIDATE = .70
MIN_GAIN = .12


def pair_set(groups):
    return {(s,t) for g in groups for s in g['source'] for t in g['target']}


def conservative_repair(source, target, existing, candidate, engine, source_lang, target_lang):
    old = components(existing, source, target)
    old_pairs, new_pairs = pair_set(old), pair_set(candidate)
    left = {s['id']:i for i,s in enumerate(source)}
    right = {s['id']:i for i,s in enumerate(target)}
    # Connected disagreement components include both old and proposed matches.
    combined = components([(s,t) for s,t in old_pairs | new_pairs], source, target)
    regions = []
    for g in combined:
        if not g['source'] or not g['target']:
            continue
        bounds = [min(left[s] for s in g['source']), max(left[s] for s in g['source']),
                  min(right[t] for t in g['target']), max(right[t] for t in g['target'])]
        regions.append(bounds)
    # Close crossed/interleaved components into whole intervals before any decision.
    merged = []
    for region in sorted(regions):
        while merged and (region[0] <= merged[-1][1] or region[2] <= merged[-1][3]):
            previous = merged.pop()
            region = [min(region[0],previous[0]),max(region[1],previous[1]),
                      min(region[2],previous[2]),max(region[3],previous[3])]
        merged.append(region)
    source_text = {s['id']:s['text'] for s in source}
    target_text = {s['id']:s['text'] for s in target}
    all_groups = old + candidate
    texts = [[(' '.join(mapping[x] for x in g[key])) for g in all_groups if g['source'] and g['target']]
             for mapping,key in ((source_text,'source'),(target_text,'target'))]
    encoded = [engine.encode(values,lang) for values,lang in zip(texts,(source_lang,target_lang))]
    def score(g):
        if not g['source'] or not g['target']:
            return 0.
        a=' '.join(source_text[x] for x in g['source'])
        b=' '.join(target_text[x] for x in g['target'])
        return float(np.dot(encoded[0][a],encoded[1][b]))
    result_pairs = set(old_pairs)
    decisions = []
    for si,sj,ti,tj in merged:
        ids = [{s['id'] for s in source[si:sj+1]},{s['id'] for s in target[ti:tj+1]}]
        before = [g for g in old if set(g['source'])<=ids[0] and set(g['target'])<=ids[1]]
        after = [g for g in candidate if set(g['source'])<=ids[0] and set(g['target'])<=ids[1]]
        bp,npairs=pair_set(before),pair_set(after)
        if bp==npairs:
            continue
        old_scores=[score(g) for g in before if g['source'] and g['target']]
        new_scores=[score(g) for g in after if g['source'] and g['target']]
        reason='accepted'
        if any(score(g)>=PROTECT and pair_set([g])!=pair_set([
                n for n in after if set(g['source'])&set(n['source']) or set(g['target'])&set(n['target'])])
                for g in before):
            reason='protect_existing_match'
        elif not {s for s,_ in bp}<={s for s,_ in npairs} or not {t for _,t in bp}<={t for _,t in npairs}:
            reason='would_drop_matched_text'
        elif not new_scores or min(new_scores)<MIN_CANDIDATE:
            reason='weak_candidate'
        elif np.mean(new_scores)-(np.mean(old_scores) if old_scores else 0)<MIN_GAIN:
            reason='insufficient_semantic_gain'
        if reason=='accepted':
            result_pairs.difference_update(bp);result_pairs.update(npairs)
        decisions.append({'source':[si,sj+1],'target':[ti,tj+1],'decision':reason,
                          'old_min':min(old_scores,default=0),'new_min':min(new_scores,default=0)})
    return components(sorted(result_pairs),source,target), decisions


def conservative_book_repair(source,target,existing,engine,source_lang,target_lang):
    """Offline whole-book feasibility check: existing anchors, DP candidates, conservative gate.

    The older anchor experiment allocates a dense matrix, so cap this lab-only path.
    Large unanchored regions retain their stored links, never force a replacement.
    """
    from align_sentences_dp import dp_align
    from repair_alignment_preview import anchored_repair
    if len(source)*len(target)>50_000_000:
        raise ValueError('Offline repair matrix limit exceeded')
    decisions=[]
    class GatedDP:
        def encode(self,texts,language): return engine.encode(texts,language)
        def align(self,left,right,sl,tl):
            vectors=[engine.encode([s['text'] for s in side],lang) for side,lang in ((left,sl),(right,tl))]
            matrices=[np.asarray([vec[s['text']] for s in side]) for vec,side in zip(vectors,(left,right))]
            with redirect_stdout(StringIO()):  # Legacy CLI logs each DP call; thousands of tiny regions are noisy.
                pairs=dp_align([s['id'] for s in left],matrices[0],[s['id'] for s in right],matrices[1])
            candidate=components([p for p in pairs if p[2]>=.35],left,right)
            ids=[{s['id'] for s in side} for side in (left,right)]
            old=[p for p in existing if p[0] in ids[0] and p[1] in ids[1]]
            groups,notes=conservative_repair(left,right,old,candidate,engine,sl,tl)
            decisions.extend(notes)
            return {'groups':groups}
    groups,details=anchored_repair(source,target,existing,GatedDP(),source_lang,target_lang)
    engine.memory.clear()
    return groups,{**details,'decisions':decisions}
