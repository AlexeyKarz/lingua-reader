# Alignment experiments — December 2026

## Conclusion

Do not replace the production aligner globally. Semantic alignment inside known
AI translation passages is promising, but wider grouping alone is not a robust
upgrade for noisy, independently translated books.

The conservative grouped-text variant correctly matched all 63 reviewed source
segments from the local **Happy Prince EN → EL A2/B1** pair. Stored proportional
links got 13/63; running the current embedding DP inside the same passage
boundaries got 56/63. This does **not** establish perfect accuracy for the book,
other language pairs, or CEFR adaptations generally.

On the **Hobbit EL → EN** sample the current aligner remained better: 65/74 exact
source target-sets, versus 57/74 for conservative grouped-text alignment. Extra
coverage frequently came from over-grouping, not better sentence matches.

## 8 December follow-up: regression analysis and conservative repair

The workflow and quality improvements are deliberately separate. No real book
was replaced, no paid translation was requested, and no deployment was changed.
Experiments read retained snapshots and use the cached local MiniLM model.

### Evaluation and findings

Added **45 agent-reviewed source mappings** in
[heldout-2026-12-08.json](heldout-2026-12-08.json): 18 Prince mappings and 27 Hobbit
mappings from two additional regions. These were read from bilingual text before
inspecting the new candidate's predictions. The conservative gate's thresholds
were fixed in advance (.75 protection, .70 candidate minimum, .12 gain); no
parameter search was performed. A unit-test-discovered protection bug (a good
match could be swallowed by a larger group) was corrected before inspecting the
initial output. The v1 guarded results are superseded by v2/v3. Whole-book v1
outputs are unaffected by that gate correction. The full-book conservative
composition is a subsequent **exploratory** check, not an independent holdout.
Labels are still correlated and agent-reviewed, not human-audited corpus accuracy.

Hobbit exact source target-sets:

| Method | Original 74 | Additional 27 | Total /101 | Fixed / regressed vs stored |
| --- | ---: | ---: | ---: | ---: |
| Stored links | 65 | 21 | 86 | 0 / 0 |
| Whole-book grouped, no normalization | 61 | 18 | 79 | 1 / 8 |
| Whole-book grouped, Greek normalization | 68 | 26 | 94 | 13 / 5 |
| Existing DP, Greek normalization, bounded windows | 70 | 27 | 97 | 13 / 2 |
| Guarded DP, Greek normalization, bounded windows | 68 | 23 | 91 | 5 / 0 |
| Stored-anchor + guarded DP, whole book | 68 | 23 | 91 | 5 / 0 |

The whole-book conservative candidate uses 1,274 stored-link semantic anchors.
It covers all 6,942 Greek and 5,959 English IDs exactly once, with no crossing
matched groups. It changes 492 source mappings, including 483 previously unmatched
sentences, and leaves no previously matched source wholly unmatched. **Most of
those changes are unreviewed**: zero regressions on 101 labels does not prove
zero regressions across the book. Its 424 accepted repair regions are therefore
offline preview material, not automatically published changes.

Prince exact mappings:

| Method | Original 63 | Additional 18 | Total /81 |
| --- | ---: | ---: | ---: |
| Stored positional links | 13 | 9 | 22 |
| Existing DP inside known passages | 56 | 17 | 73 |
| Grouped semantic alignment inside known passages | 63 | 18 | 81 |
| Whole-book semantic alignment | 61 | 17 | 78 |
| Guarded grouped repair of old positional links | 28 | 9 | 37 |

This is why preserving reliable old alignments and reusing known translation
passages must be **different strategies**. The conservative gate is unsuitable
for rescuing severely drifted positional AI links: a semantically related but
incorrect old match can block an entire repair region.

Failure analysis:

- **Over-grouping dominates the unnormalized whole-book Hobbit errors:** 16 of
  its 22 reviewed failures include the correct target plus unrelated neighbouring
  text; five are missing matches and one is shifted. For example, two Greek
  sentences about riding ponies and a third about travelling northwest become a
  3:2 group, swallowing a correct 2:1 + 1:1 split. This is not solved by a bigger
  group-size cap.
- **Greek embedding preprocessing matters.** Normalization improves both existing
  DP and grouped matching without changing displayed/stored text. It still
  introduces errors, so it remains explicit/experimental rather than a global
  default switch. The two normalized-DP regressions are a lost short genuine
  sentence (source index 2003) and an orphan closing quote incorrectly matched
  as text (2034). The guarded candidate preserves the old decisions in both.
- **Extraction damage remains distinct from matching.** The Mountain sentence
  interrupted by five artifact segments still cannot be repaired reliably by
  contiguous grouping. The new late-book review also includes a name split after
  an abbreviation and a word split across pages. Do not silently drop fragments
  just to raise coverage.
- **Anchors are not proof of correctness.** The existing-anchor/guarded candidate
  reduces measured regressions, but high cosine similarity is not calibrated
  confidence. Global strategy selection and human review remain necessary.

### Implemented application changes

1. New AI generations persist exact source/target batch provenance regardless of
   whether the worker succeeds. Reprocessing verifies IDs, text, order and full
   body coverage, then aligns within those passages in either direction. No paid
   regeneration is needed to realign valid retained passages. Legacy data is not
   guessed/backfilled from approximate links.
2. Provenance participates in snapshot fingerprints, staged Apply and exact
   Rollback. Re-extraction invalidates it. Generation now rolls back checked
   exceptions as well as runtime exceptions.
3. Admin ingestion offers read-only extraction diagnostics with neighbouring
   text, per-rule counts and prioritized findings. New uploads retain warnings
   in history. Short TXT/EPUB verse and play names are not flagged simply for
   being short; no suspected debris is automatically deleted.
4. The real Hobbit snapshot audit found **405 hints**: 261 punctuation fragments,
   139 potential boundary splits, four short unexpected-script fragments and one
   symbol-heavy fragment. These are review hints, **not 405 confirmed mistakes**.
   Detailed local output: `build/reports/ingestion-diagnostics/hobbit-el.json`.
5. `conservative_repair.py` and `ingestion_quality_experiment.py` provide the
   offline candidate, regression/fix counts, structural failure categories,
   per-source mismatches, code hashes and HTML comparison. The app's whole-book
   algorithm is not silently replaced by this experimental candidate.

### Reproduce and inspect

Final guarded/window results are in ignored `results/2026-12-08/prince-quality-v2/`
and `results/2026-12-08/hobbit-quality-v3/`. Whole-book unconstrained Hobbit output
is in `hobbit-quality-v1/whole-book-*.json`; its guarded-window results are obsolete.
Each directory contains `evaluation.json` (exact errors and regressions),
`results.json` and `comparison.html`. The full conservative candidate is in
`hobbit-quality-v3/conservative-book.json`. Reports contain book text; keep them private.
Use v2/v3 startup code hashes for candidate provenance; the first v1 runner
captured hashes at the end of execution and is not the authoritative gate run.

From the repository root, with a **fresh output directory**:

```bash
python-embed/.venv/bin/python python-embed/ingestion_quality_experiment.py \
  --dataset python-embed/experiments/results/2026-12-07/hobbit \
  --spec python-embed/experiments/alignment-2026-12-07.json \
  --holdout python-embed/experiments/heldout-2026-12-08.json \
  --book hobbit --conservative-book \
  --out python-embed/experiments/results/my-quality-run
```

Add `--whole-book` to test unconstrained alignment with and without normalization.
The offline conservative full-book path caps its dense anchor matrix at 50 million
cells; it needs a bounded-memory implementation before production integration.
No alternate model or third-party aligner was benchmarked in this follow-up.

Next release gate: independently review a larger, randomly sampled subset of the
492 proposed Hobbit changes and include another language pair, poetry and plays.
Only then expose the conservative candidate as an additional admin strategy.
Meanwhile, new AI editions can benefit from durable provenance, and extraction
warnings make existing damage visible without risky automatic cleanup.

Verification for this follow-up: **156 backend tests passed**, including the
opt-in real-snapshot diagnostic audit, **33 UI unit tests**, **23 browser tests**,
and **33 Python tests** (one optional isolated-PostgreSQL test skipped). UI lint,
production build, both Compose configurations and `git diff --check` passed.
The live local backend was not restarted, and production was not accessed.

## Scope and evaluation

- Local editions: Prince 105/106; Hobbit 100/101. No production access.
- Prince: five narrative passages, 172 English and 214 Greek segments; known
  translation-paragraph provenance supplied the boundaries. Title and final
  non-story line excluded. The local English text is itself simplified; this is
  not a fidelity evaluation against Wilde's complete original.
- Hobbit: three windows distributed through the book, totaling 218 Greek and
  191 English segments. Boundaries were selected using readable existing
  correspondences. This is not a full-book alignment benchmark.
- Reviewed 100 initial correspondence groups (102 source segments), then 35
  further groups/segments after freezing the text-based variants. Labels were
  assigned by the coding agent reading the bilingual text, not by an independent
  human annotator. Adjacent examples are correlated and not a random sample.
- The conservative text variant was introduced after observing initial
  over-grouping. No parameter grid search was performed. The pooled-conservative
  follow-up is exploratory, not a held-out model-selection result.
- Main metric: for each reviewed source segment, does its **entire target set**
  equal the reviewed target set? Oversized groups fail even when they contain the
  correct sentence. Explicit punctuation/OCR skips are included. JSON reports
  also contain exact-group counts and pair precision/recall. Cartesian expansion
  is only an evaluation convention, not a proposed reader rendering model.
- Versioned labels, window indices, edition IDs, and text fingerprints are in
  [alignment-2026-12-07.json](alignment-2026-12-07.json). Changed text fails validation.

## Results

Exact source target-sets, **not** calibrated confidence or corpus-wide accuracy:

| Variant | Prince initial /43 | Prince validation /20 | Hobbit initial /59 | Hobbit validation /15 |
| --- | ---: | ---: | ---: | ---: |
| Stored reader links | 11 | 2 | 53 | 12 |
| Current DP rerun on same windows | 40 | 16 | 53 | 12 |
| Pooled spans, max 2, coverage-weighted score | 42 | 16 | 44 | 9 |
| Pooled spans, max 4, coverage-weighted score | 40 | 18 | 28 | 8 |
| Pooled spans, max 4, conservative score | 43 | 16 | 50 | 9 |
| Text spans, max 4, coverage-weighted score | 41 | 16 | 36 | 7 |
| Text spans, max 4, conservative score | 43 | 20 | 48 | 9 |

All variants use the same local multilingual MiniLM model. Max-4 variants allow
up to four segments on either side, with at most five segments in total per
group: 1:4, 4:1, 2:3, 3:2, etc. They do not allow unbounded many-to-many groups.
They preserve sequence order and permit gaps. No Vecalign benchmark or alternate
embedding model was run in this experiment.

Coverage-weighted scoring uses `(a+b)/2 * (cosine-.45) - .08*(a+b-2)` and a .12
gap cost. Conservative scoring retains the current DP's per-match cosine reward,
.2 merge cost per additional segment and .4 gap cost. Both gate low similarities
**before** path selection; conservative threshold is .35. Unlike the existing
DP, merged candidates use normalized pooled vectors or actual combined text.

## Observations

1. **The requested 1:3 case is real.** One Prince English segment combines the end
   of the writer passage with the bird's question and attribution. Greek splits
   it into three segments. Current DP leaves part unmatched; conservative text
   grouping recovers the complete correspondence. A second 1:3 dialogue example
   in the validation region was also recovered.
2. **Proportional links drift despite full coverage.** Stored Prince links cover
   everything, but often associate adjacent, unrelated sentences. Coverage alone
   should not be treated as alignment quality.
3. **Naive many-to-many rewards over-group.** For example, a correct Hobbit
   “Sorry!” correspondence gets grouped with the following refusal of an
   adventure. This can look smoother while being less precise.
4. **OCR noise needs a separate treatment.** The Mountain window contains `SS =
   Ky SS es`, punctuation debris, and a real sentence split around five artifact
   segments. No contiguous group of at most four sentences can reconnect its two
   valid parts while excluding the intervening junk. A larger cap is not the
   right fix. Labels deliberately retain this difficult case.
5. **Sentence boundaries need repair too.** Standalone closing quotes occur in
   Hobbit; Prince has the end of “what tears were” split across source paragraphs,
   with an awkward standalone Greek translation of “were”. Alignment cannot
   recover mistranslated source fragments. Passage boundaries should be trusted
   only when extraction actually preserves semantic paragraphs.
6. **Embedding input limits matter.** The locally cached model uses a 128-token
   input limit. Auditing all stored Hobbit body text found 80/6,942 Greek and
   2/5,959 English segments longer than that, up to 298 and 212 tokens. The current
   default encoding path truncates such inputs. None of the individual sentences
   in the three experimental windows exceed 128, so this does not explain the
   measured regressions. For candidate combined spans, 203/1,191 Hobbit spans
   exceed the limit; the experiment uses pooled fallback instead of silently
   truncating them. All Prince candidate spans fit. Thus “text spans” is a hybrid
   method for Hobbit, not a pure concatenation experiment.

## Recommended next implementation

1. Add an opt-in semantic alignment pass for AI editions, constrained to their
   known translated passages. Preserve passage provenance, provide a preview,
   and retain the original links for rollback. Use the conservative grouped-text
   variant as a candidate, not an unconditional production default.
2. Fix dangling-quote and cross-page/cross-paragraph sentence fragmentation before
   sending source passages to translation. Flag OCR debris for review instead of
   forcing it into sentence matches. Keep original text available.
3. For independently uploaded editions, keep the current aligner for now. Test
   reliable anchors plus local repair of weak regions, with penalties against
   swallowing already-good matches. Benchmark a mature aligner and alternative
   embedding/preprocessing choices separately on a larger reviewed dataset.
4. Handle long embedding inputs explicitly with cached window/group embeddings;
   don't merely increase the grouping cap. Existing book extraction and paid
   translation do not need to be rerun to test this.

## Implementation follow-up: bounded passages and anchor repair

The opt-in worker in `semantic_alignment.py` now uses conservative grouped-text
alignment, explicit punctuation-only gaps, versioned embedding caches and
token-bounded windows for long inputs. Its in-process evaluation on the same five
Prince windows matched **63/63** reviewed source sentences, including validation
labels. This is a regression check on the existing sample, not a new independent
benchmark or a full-book ingestion test. Integration restricts matching to the
known translated batch; the evaluated windows are larger and do not test every
production batch boundary.

`repair_alignment_preview.py` keeps only meaningful existing 1:1 links whose
similarity is at least .75 with a .10 mutual-best margin as anchors, then repairs
the intervening regions. Large regions beyond worker limits retain their existing
links. It never writes to the database.

On the three reviewed Hobbit windows, with `polytonic-el-v1` normalization:

| Method | Exact reviewed source mappings |
| --- | ---: |
| Stored links | 65/74 |
| Anchor-constrained repair | 68/74 |

The windows yielded 16, 19 and 18 anchors respectively; none needed the large-region
fallback. Repair still regressed five previously correct source mappings
(2002, 2003, 4537–4539), while fixing eight others. OCR debris and interrupted
sentences remain difficult. This is **preview-only**, not a safe replacement for
all existing alignment rows. The earlier normalization-only current-DP experiment
also scored 70/74 on this sample, so anchoring is not yet the best candidate.

Reproduce the repair preview from the repository root with a fresh output directory:

```bash
python-embed/.venv/bin/python python-embed/repair_alignment_preview.py \
  --dataset python-embed/experiments/results/2026-12-07/hobbit \
  --spec python-embed/experiments/alignment-2026-12-07.json --book hobbit \
  --normalization polytonic-el-v1 \
  --out python-embed/experiments/results/2026-12-07/hobbit-anchor-new
```

The completed run is in `results/2026-12-07/hobbit-anchor-v1/`, with `results.json`
and `comparison.html`. No existing text, DB embeddings or alignment links were
replaced. For new ingestion, quote fragments are attached to the preceding
sentence; PDF extraction chooses native text/OCR per page and conservatively
joins obvious cross-page prose continuations. Optional visual cleanup now also
handles native-text pages. These extraction changes do not repair old stored text.

Verification: 136 backend tests, 28 UI unit tests and 22 browser tests passed;
Python discovery passed 25 tests with one optional isolated-PostgreSQL test skipped.
UI lint/build and both Compose configurations validated. A real cached-model HTTP
smoke test returned a 1:2 English–Greek group at cosine .986, and worker health was
UP. The temporary worker was stopped afterwards. The app has not been restarted
with the optional worker enabled, and no paid full-book regeneration was run.

## Reproduce / inspect locally

### Whole-book reprocessing follow-up

The new admin reprocessing flow uses `PassageAligner.align_book`, distinct from the
stored-link anchor experiment above. It derives mutual-best semantic anchors in
bounded score blocks, chooses a monotonic chain, and applies the passage engine
between anchors. Wide ambiguous intervals fail safely. Results against the same
reviewed labels, using **whole-book** snapshots and default normalization `none`:

| Book | Reviewed exact mappings | Whole-book output groups | Model/alignment time |
| --- | ---: | ---: | ---: |
| Happy Prince | 61/63 | 180 | 3 seconds |
| Hobbit | 61/74 | 5,792 | 517 seconds |

These are not new independent labels. Whole-book Prince is slightly worse than
the hand-bounded 63/63 result but substantially better than its stored positional
links (13/63). Whole-book Hobbit is worse than stored links (65/74). Do **not**
interpret the reprocessing feature as proof of better alignment for every book.
No candidates were applied to these real books. The UI requires explicit Apply,
offers a full downloadable before/after HTML comparison and exact rollback, and
leaves the worker opt-in. The experiment read existing snapshots, generated only
local embedding-cache entries, and made no paid API or database write requests.

### Original experiment commands

The experiment is separate from ingestion and never publishes alignments. Only
`snapshot` accesses PostgreSQL, in a server-enforced repeatable-read, read-only
transaction. Existing snapshot directories cannot be overwritten. Embeddings
and reports are local generated files; `results/` is gitignored because it
contains book text and vectors. No API credentials, paid models, or downloads
are used. The existing embedding model must already be cached locally.

From `python-embed/`, using an existing `DATABASE_URL`:

```bash
# New experiment output directory, not an existing snapshot:
.venv/bin/python alignment_experiment.py snapshot \
  --source 105 --target 106 --out experiments/results/my-run/prince

.venv/bin/python alignment_experiment.py run \
  --dataset experiments/results/my-run/prince \
  --windows experiments/alignment-2026-12-07.json --book prince --text-spans

.venv/bin/python alignment_experiment.py evaluate \
  --dataset experiments/results/my-run/prince \
  --labels experiments/alignment-2026-12-07.json --book prince

.venv/bin/python alignment_experiment.py evaluate \
  --dataset experiments/results/my-run/prince \
  --labels experiments/alignment-2026-12-07.json --book prince \
  --label-set validation_labels

.venv/bin/python -m unittest test_alignment_experiment -v
```

Repeat with `--source 100 --target 101`, `--book hobbit`, and a separate dataset
directory. These exact IDs/fingerprints apply only to this local dataset. For
another installation, create and review a new experiment specification.

The completed run is in `results/2026-12-07/{prince,hobbit}/`:

- `comparison.html`: expandable bilingual passages for every variant.
- `evaluation.html`: initial reviewed metrics and per-source errors.
- `validation.html`: follow-up metrics and errors.
- JSON equivalents, original read-only snapshot, and reusable NPZ caches.

Open the HTML files in a browser; no application server or visualization plugin
is needed. No reader links, book text, database embeddings, or production state
were changed. The experiment is not committed or pushed.
