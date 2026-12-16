"""Bounded passage alignment using local embeddings; no database access."""
import hashlib
import json
from pathlib import Path
import unicodedata
import uuid
from bisect import bisect_left

import numpy as np

from alignment_experiment import group_align, unit, MODEL

VERSION = 'semantic-passage-v1'
NORMALIZATIONS = ('none', 'polytonic-el-v1')


def normalize(text, language, mode='none'):
    if mode not in NORMALIZATIONS:
        raise ValueError('Unknown embedding normalization')
    if mode == 'none' or language != 'el':
        return text
    result = []
    greek = False
    for char in unicodedata.normalize('NFD', text):
        if not unicodedata.combining(char):
            greek = 'GREEK' in unicodedata.name(char, '')
        if greek and char in ('\u0313', '\u0314', '\u0345'):
            continue
        if greek and char in ('\u0300', '\u0342'):
            char = '\u0301'
        result.append(char)
    return unicodedata.normalize('NFC', ''.join(result))


def token_windows(text, tokenizer, limit):
    """Split on whitespace where possible; even overlong words must fit. No truncation."""
    def length(value):
        return len(tokenizer.encode(value, add_special_tokens=True, truncation=False))
    if length(text) <= limit:
        return [text]
    pieces = text.split()
    if len(pieces) <= 1:
        if len(text) <= 1:
            raise ValueError('Tokenizer cannot encode a character within its input limit')
        middle = len(text)//2
        return token_windows(text[:middle], tokenizer, limit) + token_windows(text[middle:], tokenizer, limit)
    result, current = [], ''
    for word in pieces:
        candidate = (current + ' ' + word).strip()
        if length(candidate) <= limit:
            current = candidate
        else:
            if current:
                result.append(current)
            parts = token_windows(word, tokenizer, limit)
            result.extend(parts[:-1])
            current = parts[-1]
    if current:
        result.append(current)
    return result


class PassageAligner:
    def __init__(self, model, cache_dir=None, normalization='none'):
        if normalization not in NORMALIZATIONS:
            raise ValueError('Unknown embedding normalization')
        self.model = model
        self.normalization = normalization
        self.cache_dir = Path(cache_dir) if cache_dir else None
        if self.cache_dir:
            self.cache_dir.mkdir(parents=True, exist_ok=True)
        self.memory = {}
        config = getattr(model[0].auto_model, 'config', None) if hasattr(model, '__getitem__') else None
        revision = getattr(config, '_commit_hash', None) or getattr(config, '_name_or_path', None)
        self.identity = json.dumps([MODEL, revision,
                                    model.max_seq_length, normalization, 'token-windows-v1'])

    def encode(self, texts, language):
        results, pending = {}, {}
        for original in texts:
            text = normalize(original, language, self.normalization)
            key = hashlib.sha256((self.identity + '\0' + language + '\0' + text).encode()).hexdigest()
            path = self.cache_dir / (key + '.npy') if self.cache_dir else None
            if key not in self.memory and path and path.exists():
                value = np.load(path, allow_pickle=False)
                if value.shape != (self.model.get_sentence_embedding_dimension(),) or not np.isfinite(value).all():
                    raise ValueError('Invalid cached embedding')
                self.memory[key] = value
            if key not in self.memory:
                pending[key] = (text, path)
            results[original] = key
        windows, locations = [], {}
        for key, (text, _) in pending.items():
            parts = token_windows(text, self.model.tokenizer, self.model.max_seq_length)
            locations[key] = (len(windows), len(parts))
            windows.extend(parts)
        if windows:
            encoded = self.model.encode(windows, batch_size=32, normalize_embeddings=True, show_progress_bar=False)
            for key, (start, count) in locations.items():
                weights = [max(1, len(self.model.tokenizer.encode(t, add_special_tokens=False)))
                           for t in windows[start:start+count]]
                value = unit(np.average(encoded[start:start+count], axis=0, weights=weights)).astype(np.float32)
                self.memory[key] = value
                path = pending[key][1]
                if path:
                    # The worker serializes inference; replacement is atomic for readers.
                    temporary = path.with_suffix('.'+uuid.uuid4().hex+'.tmp.npy')
                    np.save(temporary, value, allow_pickle=False)
                    temporary.replace(path)
        return {text: self.memory[key] for text, key in results.items()}

    def align(self, source, target, source_lang, target_lang):
        try:
            return self._align(source, target, source_lang, target_lang)
        finally:
            # Failed requests must not leave an ever-growing process cache either.
            self.memory.clear()

    def align_book(self, source, target, source_lang, target_lang):
        """Monotonic high-confidence anchors, bounded local DP; never force wide gaps."""
        try:
            for side in (source, target):
                if not side or len(side) > 20000 or sum(len(s['text']) for s in side) > 4000000:
                    raise ValueError('Book limit: 20000 sentences and 4 million characters per edition')
                if len({s['id'] for s in side}) != len(side):
                    raise ValueError('Duplicate segment IDs')
            if max(len(source), len(target)) <= 160 and max(sum(len(s['text']) for s in side) for side in (source, target)) <= 30000:
                result = self.align(source, target, source_lang, target_lang)
                return {**result, 'version': 'semantic-book-v1'}
            matrices = []
            for side, lang in ((source, source_lang), (target, target_lang)):
                encoded = self.encode([s['text'] for s in side], lang)
                matrices.append(np.asarray([encoded[s['text']] for s in side]))
                self.memory.clear()
            a, b = matrices
            row_best, row_margin = [], []
            col_top = np.full((2, len(target)), -2., dtype=np.float32)
            col_best = np.full(len(target), -1)
            # Only a small score block lives in memory, even for long books.
            for start in range(0, len(source), 128):
                scores = a[start:start+128] @ b.T
                best = scores.argmax(axis=1)
                row_best.extend(best.tolist())
                top = np.sort(scores, axis=1)[:, -2:]
                row_margin.extend((top[:, -1] - (top[:, -2] if len(target) > 1 else -2)).tolist())
                local_best = scores.argmax(axis=0)
                local_score = scores[local_best, np.arange(len(target))]
                improved = local_score > col_top[1]
                col_best[improved] = start + local_best[improved]
                col_top = np.sort(np.concatenate((col_top, scores), axis=0), axis=0)[-2:]
            candidates = []
            for i, j in enumerate(row_best):
                if (col_best[j] == i and row_margin[i] >= .10 and col_top[1,j]-col_top[0,j] >= .10
                        and float(a[i] @ b[j]) >= .75
                        and min(sum(c.isalpha() for c in side[index]['text']) for side,index in ((source,i),(target,j))) >= 15):
                    candidates.append((i,j))
            # Longest increasing subsequence avoids a single crossing anchor discarding the tail.
            tails, tail_indices, previous = [], [], []
            for k, (_, j) in enumerate(candidates):
                pos = bisect_left(tails, j)
                previous.append(tail_indices[pos-1] if pos else -1)
                if pos == len(tails):
                    tails.append(j); tail_indices.append(k)
                else:
                    tails[pos] = j; tail_indices[pos] = k
            anchors = []
            k = tail_indices[-1] if tail_indices else -1
            while k >= 0:
                anchors.append(candidates[k]); k = previous[k]
            anchors.reverse()
            groups, si, ti = [], 0, 0
            for i,j in anchors + [(len(source), len(target))]:
                left, right = source[si:i], target[ti:j]
                if left and right:
                    if max(len(left),len(right)) > 160 or max(sum(len(s['text']) for s in side) for side in (left,right)) > 30000:
                        raise ValueError('Insufficient reliable anchors: region exceeds safe passage limits. Review body starts or extraction; current edition is unchanged.')
                    groups.extend(self.align(left,right,source_lang,target_lang)['groups'])
                else:
                    groups.extend({'source':[s['id']], 'target':[], 'score':None} for s in left)
                    groups.extend({'source':[], 'target':[s['id']], 'score':None} for s in right)
                if i < len(source):
                    groups.append({'source':[source[i]['id']], 'target':[target[j]['id']], 'score':float(a[i] @ b[j])})
                si, ti = i+1, j+1
            return {'version':'semantic-book-v1', 'normalization':self.normalization, 'groups':groups}
        finally:
            self.memory.clear()

    def _align(self, source, target, source_lang, target_lang):
        for side in (source, target):
            if not side or len(side) > 160 or sum(len(s['text']) for s in side) > 30000:
                raise ValueError('Passage must have 1–160 segments and at most 30000 characters per side')
            if len({s['id'] for s in side}) != len(side):
                raise ValueError('Duplicate segment IDs')
        # Virtual skip: punctuation remains stored/displayed but cannot attract a semantic match.
        filtered = [[s for s in side if any(c.isalnum() for c in s['text'])] for side in (source, target)]
        vectors = []
        for side, language in zip(filtered, (source_lang, target_lang)):
            texts = {(end, size): ' '.join(s['text'] for s in side[end-size:end])
                     for end in range(1, len(side)+1) for size in range(1, min(4, end)+1)}
            encoded = self.encode(list(texts.values()), language)
            vectors.append({key: encoded[text] for key, text in texts.items()})
        groups = group_align(*filtered, *vectors, threshold=.35, merge_penalty=.2,
                             gap_penalty=.4, conservative=True)
        # Explicit gaps include punctuation; Java validates full coverage before accepting output.
        for side, name in ((source, 'source'), (target, 'target')):
            for sentence in side:
                if not any(c.isalnum() for c in sentence['text']):
                    groups.append({'source': [], 'target': [], name: [sentence['id']], 'score': None})
        return {'version': VERSION, 'normalization': self.normalization, 'groups': groups}
