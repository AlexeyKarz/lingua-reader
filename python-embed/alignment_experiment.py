#!/usr/bin/env python3
"""Offline alignment laboratory. The only DB operation is a read-only snapshot.

No experiment can publish alignments, change text, or overwrite DB embeddings.
Candidate groups are passages, NOT assertions of every possible sentence pair.
"""
import argparse
from collections import Counter
import hashlib
import html
import json
import os
from pathlib import Path

import numpy as np

MODEL = "sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2"


def dump(path, value):
    Path(path).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")


def snapshot(args):
    import psycopg
    from pgvector.psycopg import register_vector

    out = Path(args.out)
    if (out / 'snapshot.json').exists() or (out / 'sentence-vectors.npz').exists():
        raise ValueError('Snapshot already exists; choose a fresh output directory')
    out.mkdir(parents=True, exist_ok=True)
    # Server-enforced read-only transaction, including all helper queries.
    with psycopg.connect(os.environ["DATABASE_URL"]) as conn:
        conn.execute("set transaction isolation level repeatable read, read only")
        register_vector(conn)
        data = {"model": MODEL, "editions": [], "sentences": []}
        vectors = {}
        for side, edition_id in enumerate((args.source, args.target)):
            edition = conn.execute(
                "select e.id,e.work_id,w.title,e.lang,e.body_start_segment_id "
                "from edition e join work w on w.id=e.work_id where e.id=%s",
                (edition_id,),
            ).fetchone()
            if edition is None:
                raise ValueError(f"Edition {edition_id} does not exist")
            data["editions"].append(dict(zip(("id", "work", "title", "lang", "body_start"), edition)))
            rows = conn.execute(
                "select s.id,s.text,s.parent_id,p.cfi,p.parent_id,e.model,e.vec "
                "from segment s left join segment p on p.id=s.parent_id "
                "left join embedding e on e.segment_id=s.id "
                "where s.edition_id=%s and s.level='sentence' "
                "and (%s::bigint is null or s.id >= %s) order by s.id",
                (edition_id, edition[4], edition[4]),
            ).fetchall()
            data["sentences"].append([
                {"id": r[0], "text": r[1], "paragraph": r[2], "paragraph_ref": r[3], "chapter": r[4]}
                for r in rows
            ])
            for r in rows:
                if r[6] is not None:
                    if r[5] != MODEL:
                        raise ValueError(f"Incompatible embedding model: {r[5]}")
                    vectors[str(r[0])] = np.asarray(r[6], dtype=np.float32)
        if data["editions"][0]["work"] != data["editions"][1]["work"] or args.source == args.target:
            raise ValueError("Choose two distinct editions of the same work")
        data["existing"] = [list(r) for r in conn.execute(
            "select left_segment_id,right_segment_id,method,score from alignment "
            "where edition_src_id=%s and edition_tgt_id=%s union all "
            "select right_segment_id,left_segment_id,method,score from alignment "
            "where edition_src_id=%s and edition_tgt_id=%s",
            (args.source, args.target, args.target, args.source),
        )]
    dump(out / "snapshot.json", data)
    np.savez_compressed(out / "sentence-vectors.npz", **vectors)
    print(json.dumps({"sentences": [len(x) for x in data["sentences"]], "stored_vectors": len(vectors)}))


def unit(vectors):
    return vectors / np.maximum(np.linalg.norm(vectors, axis=-1, keepdims=True), 1e-9)


def text_fingerprint(data):
    raw = json.dumps([[(s['id'], s['text']) for s in side] for side in data['sentences']],
                     ensure_ascii=False, separators=(',', ':'))
    return hashlib.sha256(raw.encode()).hexdigest()


def load_model():
    from huggingface_hub import snapshot_download
    from sentence_transformers import SentenceTransformer
    import torch

    # Resolve a local directory so tokenizer metadata probes never need network.
    path = snapshot_download(MODEL, local_files_only=True)
    torch.set_num_threads(4)
    return SentenceTransformer(path, local_files_only=True, device="cpu")


def embed_missing(data, directory):
    cache_path = directory / "sentence-vectors.npz"
    with np.load(cache_path) as cache:
        vectors = dict(cache)
    missing = [s for side in data["sentences"] for s in side if str(s["id"]) not in vectors]
    if missing:
        model = load_model()
        encoded = model.encode([s["text"] for s in missing], batch_size=32,
                               normalize_embeddings=True, show_progress_bar=True)
        vectors.update({str(s["id"]): v for s, v in zip(missing, encoded)})
        np.savez_compressed(cache_path, **vectors)
    return vectors


def spans(sentences, vectors, max_span=4):
    """Normalized pooled embeddings. Keys are (exclusive end, span length)."""
    matrix = unit(np.asarray([vectors[str(s["id"])] for s in sentences]))
    prefix = np.vstack((np.zeros((1, matrix.shape[1])), np.cumsum(matrix, axis=0)))
    return {(end, size): unit(prefix[end] - prefix[end-size])
            for end in range(1, len(sentences)+1) for size in range(1, min(max_span, end)+1)}


def text_spans(sentences, pooled, model, cache):
    """Encode actual concatenations. Pool long groups instead of silently truncating them."""
    result = dict(pooled)
    pending = {}
    keys = {}
    long_count = 0
    for (end, size) in pooled:
        if size == 1:
            continue
        text = " ".join(s["text"] for s in sentences[end-size:end])
        tokens = len(model.tokenizer.encode(text, add_special_tokens=True, truncation=False))
        if tokens > model.max_seq_length:
            long_count += 1
            continue
        key = hashlib.sha256((MODEL + "\0" + text).encode()).hexdigest()
        keys[(end, size)] = key
        if key not in cache:
            pending[key] = text
    if pending:
        encoded = model.encode(list(pending.values()), batch_size=32,
                               normalize_embeddings=True, show_progress_bar=True)
        cache.update(zip(pending, encoded))
    for span, key in keys.items():
        result[span] = cache[key]
    return result, long_count


def group_align(source, target, source_spans, target_spans, max_span=4,
                max_total=5, threshold=.45, merge_penalty=.08, gap_penalty=.12,
                conservative=False):
    """Monotonic bounded many-to-many DP with quality gating BEFORE path selection.

    Reward scales with consumed sentence count; merges are penalized per extra
    sentence. Scores are similarities, not calibrated confidence probabilities.
    This is a research baseline, not a production-ready scoring model.
    """
    n, m = len(source), len(target)
    dp = np.full((n+1, m+1), -np.inf)
    dp[0, 0] = 0
    back = {}
    moves = [(a, b) for a in range(1, max_span+1) for b in range(1, max_span+1)
             if a+b <= max_total]
    for i in range(n+1):
        for j in range(m+1):
            if i:
                dp[i, j] = dp[i-1, j] - gap_penalty
                back[i, j] = (1, 0, None)
            if j and dp[i, j-1] - gap_penalty > dp[i, j]:
                dp[i, j] = dp[i, j-1] - gap_penalty
                back[i, j] = (0, 1, None)
            for a, b in moves:
                if i < a or j < b:
                    continue
                similarity = float(np.dot(source_spans[i, a], target_spans[j, b]))
                if similarity < threshold:
                    continue
                reward = (similarity if conservative else (a+b)/2 * (similarity-threshold)) - merge_penalty*(a+b-2)
                candidate = dp[i-a, j-b] + reward
                if candidate > dp[i, j]:
                    dp[i, j] = candidate
                    back[i, j] = (a, b, similarity)
    result = []
    i, j = n, m
    while i or j:
        a, b, score = back[i, j]
        result.append({"source": [s["id"] for s in source[i-a:i]],
                       "target": [s["id"] for s in target[j-b:j]], "score": score})
        i, j = i-a, j-b
    return result[::-1]


def components(pairs, source, target):
    """Convert stored pair links into connected groups for like-for-like display."""
    parents = {}
    def find(k):
        parents.setdefault(k, k)
        if parents[k] != k:
            parents[k] = find(parents[k])
        return parents[k]
    for s, t, *_ in pairs:
        parents[find((0, s))] = find((1, t))
    groups = {}
    for side, sentences in enumerate((source, target)):
        for s in sentences:
            group = groups.setdefault(find((side, s["id"])), {"source": [], "target": [], "score": None})
            group["source" if side == 0 else "target"].append(s["id"])
    return list(groups.values())


def stats(groups):
    return {"shapes": dict(Counter(f'{len(g["source"])}:{len(g["target"])}' for g in groups)),
            "unmatched_source": sum(len(g["source"]) for g in groups if not g["target"]),
            "unmatched_target": sum(len(g["target"]) for g in groups if not g["source"])}


def run(args):
    from align_sentences_dp import dp_align
    directory = Path(args.dataset)
    data = json.loads((directory / "snapshot.json").read_text())
    vectors = embed_missing(data, directory)
    specification = json.loads(Path(args.windows).read_text())
    windows = specification['books'][args.book]['windows'] if args.book else specification
    if args.book and specification['books'][args.book]['editions'] != [e['id'] for e in data['editions']]:
        raise ValueError('Window specification belongs to different editions')
    if args.book and specification['books'][args.book].get('text_sha256', text_fingerprint(data)) != text_fingerprint(data):
        raise ValueError('Stored text changed; review window indices and labels before rerunning')
    cache_path = directory / "span-vectors.npz"
    cache = {}
    if cache_path.exists():
        with np.load(cache_path) as stored_cache:
            cache = dict(stored_cache)
    model = load_model() if args.text_spans else None
    results = []
    for window in windows:
        source = data["sentences"][0][slice(*window["source"])]
        target = data["sentences"][1][slice(*window["target"])]
        if not source or not target:
            raise ValueError("Empty window")
        ids = [{s["id"] for s in side} for side in (source, target)]
        existing = [(s, t, score) for s, t, _, score in data["existing"] if s in ids[0] and t in ids[1]]
        matrices = [unit(np.asarray([vectors[str(s["id"])] for s in side])) for side in (source, target)]
        baseline = dp_align([s["id"] for s in source], matrices[0], [s["id"] for s in target], matrices[1])
        methods = {"stored": components(existing, source, target),
                   "current_dp": components([p for p in baseline if p[2] >= .35], source, target)}
        pooled = [spans(side, vectors) for side in (source, target)]
        methods["pooled_2"] = group_align(source, target, *pooled, max_span=2, max_total=3)
        methods["pooled_4"] = group_align(source, target, *pooled)
        methods["pooled_4_conservative"] = group_align(source, target, *pooled, threshold=.35,
                                                      merge_penalty=.2, gap_penalty=.4, conservative=True)
        long_spans = 0
        if model:
            combined = [text_spans(side, p, model, cache) for side, p in zip((source, target), pooled)]
            methods["text_4"] = group_align(source, target, *[x[0] for x in combined])
            # Ablation: retain the existing DP's per-match reward and penalties,
            # instead of rewarding every sentence consumed by a large group.
            methods["text_4_conservative"] = group_align(
                source, target, *[x[0] for x in combined], threshold=.35,
                merge_penalty=.2, gap_penalty=.4, conservative=True)
            long_spans = sum(x[1] for x in combined)
        result = {"window": window, "sentences": [source, target], "methods": methods,
                  "stats": {k: stats(v) for k, v in methods.items()}, "long_spans_pooled": long_spans}
        results.append(result)
        print(json.dumps({"window": window["name"], "stats": result["stats"], "long_spans_pooled": long_spans}), flush=True)
    if model:
        np.savez_compressed(cache_path, **cache)
    dump(directory / "results.json", results)
    render(directory, results)


def render(directory, results):
    parts = ['<!doctype html><meta charset="utf-8"><title>Alignment experiment</title>',
             '<style>body{font:17px/1.6 system-ui;margin:2rem;color:#242424;background:#faf9f5}'
             'table{border-collapse:collapse;width:100%;table-layout:fixed}td,th{padding:12px;border:1px solid #ccc;vertical-align:top}'
             'small{color:#626262}summary{cursor:pointer;font-size:20px;margin-top:24px}.gap{background:#ffead8}'
             'p{margin:0 0 10px}code{font-size:13px}</style>',
             '<h1>Offline alignment comparison</h1><p>No database changes. Similarity scores are not confidence probabilities. '
             'Each row is a corresponding passage, not a Cartesian set of sentence translations.</p>']
    for result in results:
        parts.append('<h2>' + html.escape(result['window']['name']) + '</h2>')
        lookup = {s['id']: s for side in result['sentences'] for s in side}
        for name, groups in result['methods'].items():
            parts.append(f'<details><summary>{html.escape(name)} — {html.escape(str(result["stats"][name]))}</summary><table><tr><th>Source</th><th>Target</th></tr>')
            for group in groups:
                parts.append('<tr' + (' class="gap"' if not group['source'] or not group['target'] else '') + '>')
                for side in ('source', 'target'):
                    text = ''.join(f'<p><small>{i}</small> {html.escape(lookup[i]["text"])}</p>' for i in group[side])
                    parts.append(f'<td>{text or "—"}</td>')
                parts.append('</tr>')
            parts.append('</table></details>')
    (directory / 'comparison.html').write_text(''.join(parts), encoding='utf-8')


def evaluate(args):
    directory = Path(args.dataset)
    data = json.loads((directory / 'snapshot.json').read_text())
    results = json.loads((directory / 'results.json').read_text())
    specification = json.loads(Path(args.labels).read_text())
    book = specification['books'][args.book]
    if book['editions'] != [e['id'] for e in data['editions']]:
        raise ValueError('Labels belong to different editions')
    if book.get('text_sha256', text_fingerprint(data)) != text_fingerprint(data):
        raise ValueError('Labels belong to different text; review them before evaluating')
    labels = [([data['sentences'][0][i]['id'] for i in source],
               [data['sentences'][1][i]['id'] for i in target]) for source, target in book[args.label_set]]
    lookup = {s['id']: s for side in data['sentences'] for s in side}
    output = {'caveat': specification['description'], 'editions': book['editions'], 'label_set': args.label_set,
              'labeled_groups': len(labels), 'labeled_source_sentences': sum(len(s) for s, _ in labels),
              'snapshot_sha256': hashlib.sha256((directory / 'snapshot.json').read_bytes()).hexdigest(),
              'methods': {}}
    for method in results[0]['methods']:
        groups = [g for r in results for g in r['methods'][method]]
        by_source = {sid: g for g in groups for sid in g['source']}
        if any(s not in by_source for source, _ in labels for s in source):
            raise ValueError('Some labeled source sentences were not processed by this experiment')
        exact = 0
        correct_sentences = 0
        tp = fp = fn = 0
        errors = []
        for source, target in labels:
            expected = set(target)
            candidates = [by_source.get(s, {'source': [], 'target': []}) for s in source]
            group_correct = all(set(g['source']) == set(source) and set(g['target']) == expected for g in candidates)
            exact += group_correct
            for sid, candidate in zip(source, candidates):
                actual = set(candidate['target'])
                correct_sentences += actual == expected
                tp += len(actual & expected)
                fp += len(actual - expected)
                fn += len(expected - actual)
                if actual != expected:
                    errors.append({'source': sid, 'expected': sorted(expected), 'actual': sorted(actual)})
        output['methods'][method] = {
            'exact_groups': exact, 'exact_source_sentences': correct_sentences,
            'link_precision': tp/(tp+fp) if tp+fp else 0,
            'link_recall': tp/(tp+fn) if tp+fn else 0,
            'errors': errors,
        }
    prefix = 'validation' if args.label_set == 'validation_labels' else 'evaluation'
    dump(directory / f'{prefix}.json', output)
    print(json.dumps({k: v for k, v in output.items() if k != 'methods'}, ensure_ascii=False))
    parts = ['<!doctype html><meta charset="utf-8"><title>Reviewed alignment results</title>',
             '<style>body{font:17px/1.6 system-ui;margin:2rem;background:#faf9f5;color:#242424}'
             'table{border-collapse:collapse;width:100%;table-layout:fixed}td,th{padding:12px;border:1px solid #ccc;vertical-align:top}'
             'small{color:#626262}</style>', '<h1>Reviewed alignment results</h1>',
             '<p>' + html.escape(specification['description']) + '</p>',
             '<p>Exact target sets penalize over-grouping. Pair precision/recall expand groups only as an evaluation convention; '
             'they do not imply every sentence individually translates every other sentence. No database changes.</p>',
             '<table><tr><th>Method</th><th>Exact groups</th><th>Exact source target-sets</th><th>Link precision / recall</th></tr>']
    for method, metrics in output['methods'].items():
        summary = {k: v for k, v in metrics.items() if k != 'errors'}
        print(method, json.dumps(summary))
        parts.append(f'<tr><td>{method}</td><td>{metrics["exact_groups"]}/{len(labels)}</td>'
                     f'<td>{metrics["exact_source_sentences"]}/{output["labeled_source_sentences"]}</td>'
                     f'<td>{metrics["link_precision"]:.1%} / {metrics["link_recall"]:.1%}</td></tr>')
    parts.append('</table><p><a href="comparison.html">All experimental passages</a></p>')
    def texts(ids):
        return ''.join(f'<p><small>{i}</small> {html.escape(lookup[i]["text"])}</p>' for i in ids) or '—'
    for method, metrics in output['methods'].items():
        parts.append(f'<details><summary>{method}: {len(metrics["errors"])} reviewed source errors</summary>'
                     '<table><tr><th>Source</th><th>Expected target</th><th>Actual target</th></tr>')
        for error in metrics['errors']:
            parts.append('<tr><td>' + texts([error['source']]) + '</td><td>' + texts(error['expected'])
                         + '</td><td>' + texts(error['actual']) + '</td></tr>')
        parts.append('</table></details>')
    (directory / f'{prefix}.html').write_text(''.join(parts), encoding='utf-8')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    snap = commands.add_parser('snapshot')
    snap.add_argument('--source', type=int, required=True)
    snap.add_argument('--target', type=int, required=True)
    snap.add_argument('--out', required=True)
    experiment = commands.add_parser('run')
    experiment.add_argument('--dataset', required=True)
    experiment.add_argument('--windows', required=True, help='JSON [{name,source:[start,end],target:[start,end]}], zero-based, end-exclusive')
    experiment.add_argument('--book', help='Select a book from a versioned experiment specification instead of a bare windows list')
    experiment.add_argument('--text-spans', action='store_true')
    review = commands.add_parser('evaluate')
    review.add_argument('--dataset', required=True)
    review.add_argument('--labels', required=True)
    review.add_argument('--book', required=True)
    review.add_argument('--label-set', choices=['labels', 'validation_labels'], default='labels')
    args = parser.parse_args()
    {'snapshot': snapshot, 'run': run, 'evaluate': evaluate}[args.command](args)


if __name__ == '__main__':
    main()
