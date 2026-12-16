import { useEffect, useState } from 'react'
import { csrfFetch } from './csrfFetch'

type Edition = {id: number; workId: number; title: string; lang: string; translator?: string; cefrLevel?: string; generated: boolean; fileAvailable: boolean}
type Sample = {source: string[]; target: string[]; score: number}
type Diagnostic = {editionId: number; sentences: number; warningCount: number; counts: Record<string,number>; findings: {segmentId: number; rule: string; text: string; explanation: string; previousText?: string; nextText?: string}[]; truncated: boolean}
type Preview = {sourceSentences: number; targetSentences: number; sourceMatched: number; targetMatched: number; samples: Sample[]; diagnostics?: Diagnostic[]}
type Run = {id: number; status: string; title?: string; request?: {sourceId: number; targetId: number}; error?: string; preview?: {before: Preview; after: Preview; pairsRebuilt: number; textChanged: boolean; note: string; strategies?: string[]}}

function Diagnostics({reports}: {reports: Diagnostic[]}) {
    return <div className="space-y-3">{reports.map(report => <details key={report.editionId}>
        <summary className="cursor-pointer">Edition #{report.editionId}: {report.warningCount} review hint(s) across {report.sentences} sentences</summary>
        <p>These are heuristic warnings, not confirmed errors. Names, dialogue, refrains and verse can be valid. No text is changed or hidden.</p>
        <p>{Object.entries(report.counts).map(([rule,count]) => `${rule.replaceAll('_',' ')}: ${count}`).join(' · ')}</p>
        <ol className="space-y-3 mt-3 max-h-96 overflow-auto">{report.findings.map((finding,i) => <li key={i} className="break-words border-b pb-3">
            <p className="font-semibold">#{finding.segmentId} · {finding.rule.replaceAll('_',' ')}</p><p>{finding.text}</p><p>{finding.explanation}</p>
            {(finding.previousText || finding.nextText) && <details><summary className="cursor-pointer">Surrounding text</summary>
                {finding.previousText && <p>Before: {finding.previousText}</p>}{finding.nextText && <p>After: {finding.nextText}</p>}
            </details>}
        </li>)}</ol>
        {report.truncated && <p>Showing 200 prioritized hints; counts include all findings.</p>}
    </details>)}</div>
}

async function responseJson(response: Response) {
    if (!response.ok) {
        const text = await response.text()
        let message = response.headers.get('content-type')?.includes('text/html')
            ? `Reprocessing endpoint unavailable (HTTP ${response.status}). Check the backend version and admin access.`
            : text || `Request failed (${response.status})`
        try { const body = JSON.parse(text); message = body.message || body.error || message } catch { /* plain text */ }
        throw new Error(message)
    }
    return response.status === 204 || response.headers.get('content-length') === '0' ? null : response.json()
}

export default function ReprocessingPanel() {
    const [open, setOpen] = useState(false)
    const [enabled, setEnabled] = useState(false)
    const [configuration, setConfiguration] = useState<'loading' | 'ready' | 'error'>('loading')
    const [editions, setEditions] = useState<Edition[]>([])
    const [history, setHistory] = useState<Run[]>([])
    const [sourceId, setSourceId] = useState('')
    const [targetId, setTargetId] = useState('')
    const [mode, setMode] = useState('alignment')
    const [selected, setSelected] = useState<number[]>([])
    const [regenerateId, setRegenerateId] = useState('')
    const [files, setFiles] = useState<Record<number, File>>({})
    const [cleanup, setCleanup] = useState(false)
    const [paid, setPaid] = useState(false)
    const [model, setModel] = useState('')
    const [sourceStart, setSourceStart] = useState('')
    const [targetStart, setTargetStart] = useState('')
    const [run, setRun] = useState<Run | null>(null)
    const [busy, setBusy] = useState(false)
    const [error, setError] = useState('')
    const [reviewed, setReviewed] = useState(false)
    const [diagnostics, setDiagnostics] = useState<Diagnostic[]>([])
    const source = editions.find(e => e.id === Number(sourceId))
    const targets = editions.filter(e => e.workId === source?.workId && e.lang !== source?.lang)
    const target = targets.find(e => e.id === Number(targetId))
    const pair = [source, target].filter((e): e is Edition => !!e)
    const paidOperation = mode === 'regenerate' || mode === 'extraction' && cleanup
    const active = run?.status === 'PENDING' || run?.status === 'RUNNING'
    const prepareBlocked = busy ? 'Please wait for the current request to finish.'
        : active ? `Reprocessing #${run.id} is already preparing. Its progress appears below.`
        : configuration === 'loading' ? 'Loading reprocessing configuration…'
        : configuration === 'error' ? 'Could not load reprocessing configuration. Close and reopen this panel to retry.'
        : !enabled ? 'The alignment worker is not configured. Enable it and restart the backend before preparing a replacement.'
        : !source || !target ? 'Choose both editions to prepare a replacement.'
        : mode === 'extraction' && !selected.length ? 'Select at least one uploaded edition to re-extract.'
        : mode === 'extraction' && selected.some(id => !editions.find(e => e.id === id)?.fileAvailable && !files[id]) ? 'Attach a replacement file for each selected edition whose retained file is missing.'
        : mode === 'regenerate' && !regenerateId ? 'Choose the AI edition to regenerate.'
        : paidOperation && !paid ? 'Confirm the paid AI requests before preparing this replacement.' : ''
    const label = (edition: Edition) => `${edition.lang.toUpperCase()} · ${edition.translator || (edition.generated ? 'AI' : 'Uploaded')} ${edition.cefrLevel || ''} · #${edition.id}`

    async function inspectExtraction() {
        setBusy(true);setError('');setDiagnostics([])
        try {setDiagnostics(await Promise.all(pair.map(e => fetch(`/api/admin/ingest/reprocess/diagnostics/${e.id}`).then(responseJson))))}
        catch(e) {setError(e instanceof Error ? e.message : 'Could not inspect extraction')}
        finally {setBusy(false)}
    }

    async function refreshHistory() {
        setHistory(await responseJson(await fetch('/api/admin/ingest/reprocess')))
    }
    useEffect(() => {
        if (!open) return
        let cancelled = false
        fetch('/api/admin/ingest/reprocess/options').then(responseJson)
            .then(options => { if (!cancelled) { setEditions(options.editions); setEnabled(options.enabled); setConfiguration('ready') } })
            .catch(e => { if (!cancelled) { setConfiguration('error'); setError(String(e.message)) } })
        fetch('/api/admin/ingest/reprocess').then(responseJson)
            .then(jobs => { if (!cancelled) setHistory(jobs) })
            .catch(e => { if (!cancelled) setError(String(e.message)) })
        return () => { cancelled = true }
    }, [open])
    useEffect(() => {
        if (!open || !active || !run) return
        let cancelled = false
        const timer = window.setInterval(() => {
            fetch(`/api/admin/ingest/reprocess/${run.id}`).then(responseJson).then(value => {
                if (!cancelled) { setRun(value); if (!['PENDING', 'RUNNING'].includes(value.status)) void refreshHistory().catch(e => setError(e.message)) }
            }).catch(e => { if (!cancelled) setError(e.message) })
        }, 2000)
        return () => { cancelled = true; window.clearInterval(timer) }
    }, [open, active, run])

    async function prepare() {
        if (prepareBlocked) { setError(prepareBlocked); return }
        if (!source || !target) { setError('Choose both editions.'); return }
        setBusy(true); setError(''); setReviewed(false)
        try {
            const replacementFiles: Record<number, string> = {}
            if (mode === 'extraction') for (const id of selected) if (files[id]) {
                const body = new FormData(); body.append('file', files[id])
                const uploaded = await responseJson(await csrfFetch('/api/admin/ingest/reprocess/file', {method: 'POST', body}))
                replacementFiles[id] = uploaded.fileSpec
            }
            const created = await responseJson(await csrfFetch('/api/admin/ingest/reprocess', {
                method: 'POST', headers: {'Content-Type': 'application/json'},
                body: JSON.stringify({sourceId: source.id, targetId: target.id, mode,
                    editionIds: mode === 'extraction' ? selected : [], regenerateId: mode === 'regenerate' ? Number(regenerateId) : null,
                    confirmPaid: paid, ocrCleanup: mode === 'extraction' && cleanup, model: model || null,
                    replacementFiles, sourceStart: sourceStart || null, targetStart: targetStart || null}),
            }))
            setRun(created); await refreshHistory()
        } catch (e) { setError(e instanceof Error ? e.message : 'Could not prepare replacement') }
        finally { setBusy(false) }
    }

    async function publish(action: 'apply' | 'rollback') {
        if (!run) return
        setBusy(true); setError('')
        try {
            const response = await csrfFetch(`/api/admin/ingest/reprocess/${run.id}/${action}`, {method: 'POST'})
            if (!response.ok) await responseJson(response)
            setRun(await responseJson(await fetch(`/api/admin/ingest/reprocess/${run.id}`)))
            setReviewed(false); await refreshHistory()
        } catch (e) { setError(e instanceof Error ? e.message : 'Could not apply change') }
        finally { setBusy(false) }
    }

    return <details className="surface-panel rounded-[28px] p-6 space-y-4" onToggle={event => setOpen(event.currentTarget.open)}>
        <summary className="cursor-pointer text-lg font-semibold">Reprocess existing pairs</summary>
        {open && <div className="space-y-5 mt-5">
            <p>Prepare a replacement, compare the preview, then apply it. Current books remain available until you apply. A failed preparation leaves them unchanged.</p>
            <div className="grid gap-4 md:grid-cols-2">
                <label className="space-y-2">First edition<select aria-label="Reprocess first edition" className="input w-full" disabled={busy} value={sourceId} onChange={e => {setSourceId(e.target.value); setTargetId(''); setSelected([]); setRegenerateId(''); setFiles({});setDiagnostics([]);setSourceStart('');setTargetStart('')}}>
                    <option value="">Choose a book and edition</option>{editions.map(e => <option key={e.id} value={e.id}>{e.title} — {label(e)}</option>)}
                </select></label>
                <label className="space-y-2">Other edition<select aria-label="Reprocess other edition" className="input w-full" disabled={busy} value={targetId} onChange={e => {setTargetId(e.target.value); setSelected([]); setRegenerateId(''); setFiles({});setDiagnostics([]);setTargetStart('')}}>
                    <option value="">Choose its counterpart</option>{targets.map(e => <option key={e.id} value={e.id}>{label(e)}</option>)}
                </select></label>
            </div>
            <button type="button" className="btn-secondary" disabled={busy || !target} onClick={() => void inspectExtraction()}>Inspect extraction (read-only)</button>
            <Diagnostics reports={diagnostics} />
            <label className="block space-y-2">Operation<select aria-label="Reprocessing operation" className="input w-full" value={mode} onChange={e => {setMode(e.target.value); setPaid(false)}}>
                <option value="alignment">Rebuild alignment — keep text and translations</option>
                <option value="extraction">Reprocess uploaded editions — extract, embed and align</option>
                <option value="regenerate">Regenerate AI translation — paid requests</option>
            </select></label>
            {mode === 'alignment' && <p>No OCR or translation calls. Reuses stored text; local embedding cache supplies any missing vectors. Matching is experimental—review before applying.</p>}
            {mode === 'extraction' && <div className="space-y-3">
                <p>Select uploaded editions to rebuild. Existing AI translations are kept. Other pairs sharing these editions are also realigned; any failure cancels the entire preparation.</p>
                {pair.filter(e => !e.generated).map(e => <div key={e.id} className="space-y-2">
                    <label className="flex gap-2 items-center"><input type="checkbox" checked={selected.includes(e.id)} onChange={event => setSelected(event.target.checked ? [...selected,e.id] : selected.filter(id => id !== e.id))} />Re-extract {label(e)}</label>
                    {selected.includes(e.id) && <label className="block">{e.fileAvailable ? 'Retained file available. Optional replacement:' : 'Retained file missing. Upload it again:'}
                        <input aria-label={`Replacement file ${e.lang}`} className="block max-w-full" type="file" accept=".pdf,.epub,.txt" onChange={event => {const file=event.target.files?.[0]; setFiles(old => {const next={...old}; if(file) next[e.id]=file; else delete next[e.id]; return next})}} />
                    </label>}
                </div>)}
                <label className="flex gap-2 items-center"><input type="checkbox" checked={cleanup} onChange={e => {setCleanup(e.target.checked);setPaid(false)}} />Use paid AI cleanup for PDF pages</label>
            </div>}
            {mode === 'regenerate' && <label className="block space-y-2">AI edition to regenerate<select aria-label="AI edition to regenerate" className="input w-full" value={regenerateId} onChange={e => setRegenerateId(e.target.value)}>
                <option value="">Choose an AI edition</option>{pair.filter(e => e.generated).map(e => <option key={e.id} value={e.id}>{label(e)}</option>)}
            </select><span className="block">The other edition must be its original generation source. Keeps its translator credit and CEFR level; uses current generation defaults (250,000 source-character limit).</span></label>}
            <details className="space-y-3"><summary className="cursor-pointer">Advanced: body starts and model</summary>
                <p>Leave starts empty to preserve existing body markers. If extraction changes the opening sentence, provide a unique fragment where the main text starts.</p>
                <label className="block">First edition starts at<input className="input w-full" value={sourceStart} onChange={e => setSourceStart(e.target.value)} /></label>
                <label className="block">Other edition starts at<input className="input w-full" value={targetStart} onChange={e => setTargetStart(e.target.value)} /></label>
                {paidOperation && <label className="block">AI model (empty uses configured default)<input className="input w-full" value={model} onChange={e => setModel(e.target.value)} /></label>}
            </details>
            {paidOperation && <label className="flex gap-2 items-start"><input type="checkbox" checked={paid} onChange={e => setPaid(e.target.checked)} />I authorize paid AI requests during preparation, even if I do not apply the result.</label>}
            {error && <p role="alert" className="text-red-600 break-words">{error}</p>}
            <div className="space-y-2">
                <button type="button" className="btn" aria-describedby="reprocess-prepare-hint" disabled={!!prepareBlocked} onClick={() => void prepare()}>{busy ? 'Working…' : 'Prepare replacement'}</button>
                <p id="reprocess-prepare-hint" role="status">{prepareBlocked || 'Ready to prepare a preview. Your current books stay unchanged until you explicitly apply it.'}</p>
                {configuration === 'ready' && !enabled && <details><summary className="cursor-pointer">Alignment worker setup</summary>
                    <p>Set MLR_ALIGNMENT_URL and start the alignment service. Rebuilding the backend alone does not enable this optional worker. Saved previews, extraction inspection and rollback remain available.</p>
                </details>}
            </div>
            {run && <section className="space-y-4" aria-label="Reprocessing result">
                <h3 className="font-semibold">Reprocessing #{run.id} · {run.status}</h3>
                {run.title && <p>{run.title}{run.request && ` · Editions #${run.request.sourceId} ↔ #${run.request.targetId}`}</p>}
                {active && <p>Preparing in the background. You can leave this page and return to history.</p>}
                {run.error && <p role="alert" className="text-red-600 break-words">{run.error}</p>}
                {run.preview && <>
                    <p>{run.preview.pairsRebuilt} pair(s) rebuilt. {run.preview.note}</p>
                    {run.preview.strategies?.map(strategy => <p key={strategy}>{strategy}</p>)}
                    <a className="btn-secondary inline-block" href={`/api/admin/ingest/reprocess/${run.id}/comparison`} download>Download full before/after comparison</a>
                    <div className="grid gap-5 md:grid-cols-2">{(['before','after'] as const).map(key => {
                        const p=run.preview![key]
                        return <div key={key} className="min-w-0"><h4 className="font-semibold">{key === 'before' ? 'Current at preparation' : 'Prepared replacement'}</h4>
                            <p>{p.sourceMatched}/{p.sourceSentences} first-edition sentences matched · {p.targetMatched}/{p.targetSentences} counterpart sentences matched</p>
                            <Diagnostics reports={p.diagnostics || []} />
                            <details><summary className="cursor-pointer">Inspect opening matches</summary><ol className="space-y-3 mt-3">{p.samples.map((sample,i) => <li key={i} className="border-b pb-3 break-words"><p>{sample.source.join(' ')}</p><p className="mt-2">{sample.target.join(' ')}</p></li>)}</ol></details>
                        </div>
                    })}</div>
                </>}
                {(run.status === 'READY' || run.status === 'APPLIED') && <>
                    <label className="flex gap-2 items-start"><input type="checkbox" checked={reviewed} onChange={e => setReviewed(e.target.checked)} />{run.status === 'READY' ? 'I reviewed the preview and want to replace the affected content and matches.' : 'Restore the exact content and alignments from before this run. Rollback is blocked if the work has changed since.'}</label>
                    <button type="button" className="btn-secondary" disabled={busy || !reviewed} onClick={() => void publish(run.status === 'READY' ? 'apply' : 'rollback')}>{run.status === 'READY' ? 'Apply replacement' : 'Roll back this run'}</button>
                </>}
            </section>}
            {!!history.length && <section className="space-y-2"><h3 className="font-semibold">Reprocessing history</h3>{history.map(job => <button key={job.id} type="button" className="btn-secondary mr-2 mb-2" disabled={busy} onClick={() => {setReviewed(false);fetch(`/api/admin/ingest/reprocess/${job.id}`).then(responseJson).then(setRun).catch(e => setError(e.message))}}>#{job.id} · {job.title} · {job.status}</button>)}</section>}
        </div>}
    </details>
}
