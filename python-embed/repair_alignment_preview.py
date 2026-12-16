#!/usr/bin/env python3
"""Read an offline snapshot and preview anchor-constrained repair. NEVER publishes to DB."""
import argparse
import json
from pathlib import Path

import numpy as np

from alignment_experiment import components, load_model, render, stats, text_fingerprint
from semantic_alignment import PassageAligner, NORMALIZATIONS


def anchored_repair(source, target, existing, aligner, source_lang, target_lang):
    old = components(existing, source, target)
    left = {s['id']: i for i, s in enumerate(source)}
    right = {s['id']: i for i, s in enumerate(target)}
    a = aligner.encode([s['text'] for s in source], source_lang)
    b = aligner.encode([s['text'] for s in target], target_lang)
    scores = np.asarray([a[s['text']] for s in source]) @ np.asarray([b[s['text']] for s in target]).T
    anchors = []
    for group in old:
        if len(group['source']) != 1 or len(group['target']) != 1:
            continue
        i, j = left[group['source'][0]], right[group['target'][0]]
        # Existing 1:1, mutual best, sufficient margin, and meaningful lexical content.
        if sum(c.isalpha() for c in source[i]['text']) < 15 or sum(c.isalpha() for c in target[j]['text']) < 15:
            continue
        row = np.delete(scores[i], j)
        column = np.delete(scores[:, j], i)
        other = max(float(row.max()) if len(row) else -1, float(column.max()) if len(column) else -1)
        if scores[i, j] >= .75 and scores[i, j] - other >= .10:
            anchors.append((i, j, float(scores[i, j])))
    # Never accept crossing anchors; existing links are evidence, not ground truth.
    ordered = []
    for anchor in sorted(anchors):
        if not ordered or anchor[1] > ordered[-1][1]:
            ordered.append(anchor)
    groups, unchanged_regions = [], 0
    previous_i = previous_j = -1
    for i, j, score in ordered + [(len(source), len(target), None)]:
        s, t = source[previous_i+1:i], target[previous_j+1:j]
        if not s or not t:
            groups.extend({'source': [x['id']], 'target': [], 'score': None} for x in s)
            groups.extend({'source': [], 'target': [x['id']], 'score': None} for x in t)
        elif len(s) <= 160 and len(t) <= 160 and max(sum(len(x['text']) for x in side) for side in (s,t)) <= 30000:
            groups.extend(aligner.align(s, t, source_lang, target_lang)['groups'])
        else:
            # Bounded resource usage. Do not silently drop a too-large region.
            si, ti = {x['id'] for x in s}, {x['id'] for x in t}
            groups.extend(components([p for p in existing if p[0] in si and p[1] in ti], s, t))
            unchanged_regions += 1
        if score is not None:
            groups.append({'source': [source[i]['id']], 'target': [target[j]['id']], 'score': score})
        previous_i, previous_j = i, j
    return groups, {'anchors': len(ordered), 'unchanged_large_regions': unchanged_regions}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--dataset', required=True)
    parser.add_argument('--spec', required=True)
    parser.add_argument('--book', required=True)
    parser.add_argument('--normalization', choices=NORMALIZATIONS, default='none')
    parser.add_argument('--out', required=True, help='Fresh output directory; no overwriting previous runs')
    args = parser.parse_args()
    destination = Path(args.out)
    if destination.exists():
        raise ValueError('Choose a fresh preview output directory')
    data = json.loads((Path(args.dataset)/'snapshot.json').read_text())
    spec = json.loads(Path(args.spec).read_text())['books'][args.book]
    if [e['id'] for e in data['editions']] != spec['editions'] or text_fingerprint(data) != spec['text_sha256']:
        raise ValueError('Snapshot does not match reviewed specification')
    destination.mkdir(parents=True)
    engine = PassageAligner(load_model(), destination/'cache', args.normalization)
    results = []
    for window in spec['windows']:
        source, target = [data['sentences'][i][slice(*window[k])] for i,k in enumerate(('source','target'))]
        source_ids, target_ids = {s['id'] for s in source}, {s['id'] for s in target}
        pairs = [(s,t,score) for s,t,_,score in data['existing'] if s in source_ids and t in target_ids]
        groups, details = anchored_repair(source, target, pairs, engine, *[e['lang'] for e in data['editions']])
        methods = {'stored': components(pairs, source, target), 'anchored_repair': groups}
        results.append({'window': window, 'sentences': [source,target], 'methods': methods,
                        'stats': {name: stats(value) for name,value in methods.items()}, 'repair': details})
        print(window['name'], details, flush=True)
    (destination/'results.json').write_text(json.dumps(results, ensure_ascii=False, indent=2))
    render(destination, results)


if __name__ == '__main__':
    main()
