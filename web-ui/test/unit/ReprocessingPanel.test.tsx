import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import ReprocessingPanel from '../../src/ReprocessingPanel'

const editions = [
    {id: 1,workId: 5,title: 'Test story',lang: 'en',generated: false,fileAvailable: true},
    {id: 2,workId: 5,title: 'Test story',lang: 'el',generated: true,fileAvailable: false},
]
const preview = {sourceSentences: 1,targetSentences: 2,sourceMatched: 1,targetMatched: 2,samples: []}
function install(options = {enabled: true, editions}) {
    const fetchMock=vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url=String(input)
        let body: unknown={}
        if(url.endsWith('/csrf')) body={headerName:'X-CSRF-TOKEN',token:'test'}
        else if(url.endsWith('/options')) body=options
        else if(url.includes('/diagnostics/')) body={editionId:Number(url.split('/').pop()),sentences:2,warningCount:1,counts:{punctuation_fragment:1},findings:[{segmentId:99,rule:'punctuation_fragment',text:'»',explanation:'Review the preceding sentence.'}],truncated:false}
        else if(url.endsWith('/reprocess') && init?.method === 'POST') body={id:7,status:'PENDING'}
        else if(url.endsWith('/reprocess')) body=[{id:7,status:'READY',title:'Test story'}]
        else if(url.endsWith('/7')) body={id:7,status:'READY',preview:{before:preview,after:preview,pairsRebuilt:1,textChanged:false,note:'Review matches'}}
        else if(url.endsWith('/apply')) return new Response(null,{status:204})
        return new Response(JSON.stringify(body),{headers:{'Content-Type':'application/json'}})
    })
    vi.stubGlobal('fetch',fetchMock)
    return fetchMock
}
async function openAndSelect() {
    render(<ReprocessingPanel />)
    const summary=screen.getByText('Reprocess existing pairs')
    const details=summary.closest('details')!
    details.open=true;fireEvent(details,new Event('toggle'))
    await screen.findAllByRole('option',{name:/Test story/})
    fireEvent.change(screen.getByLabelText('Reprocess first edition'),{target:{value:'1'}})
    fireEvent.change(screen.getByLabelText('Reprocess other edition'),{target:{value:'2'}})
}

describe('ReprocessingPanel',() => {
    it('defaults to alignment-only and does not send regeneration or extraction flags',async () => {
        const fetchMock=install();await openAndSelect()
        expect((screen.getByLabelText('Reprocessing operation') as HTMLSelectElement).value).toBe('alignment')
        expect(screen.getByRole('button',{name:'Prepare replacement'}).classList.contains('btn')).toBe(true)
        expect(screen.getByRole('button',{name:'Prepare replacement'}).getAttribute('aria-describedby')).toBe('reprocess-prepare-hint')
        expect(screen.getByRole('status').textContent).toContain('Ready to prepare a preview')
        fireEvent.click(screen.getByRole('button',{name:'Prepare replacement'}))
        await waitFor(()=>expect(fetchMock.mock.calls.some(([url,init])=>String(url).endsWith('/reprocess') && init?.method==='POST')).toBe(true))
        const call=fetchMock.mock.calls.find(([url,init])=>String(url).endsWith('/reprocess') && init?.method==='POST')!
        expect(JSON.parse(String(call[1]?.body))).toMatchObject({sourceId:1,targetId:2,mode:'alignment',editionIds:[],regenerateId:null,confirmPaid:false,ocrCleanup:false})
    })
    it('requires explicit paid consent for regeneration',async () => {
        install();await openAndSelect()
        fireEvent.change(screen.getByLabelText('Reprocessing operation'),{target:{value:'regenerate'}})
        fireEvent.change(screen.getByLabelText('AI edition to regenerate'),{target:{value:'2'}})
        expect((screen.getByRole('button',{name:'Prepare replacement'}) as HTMLButtonElement).disabled).toBe(true)
        expect(screen.getByRole('status').textContent).toContain('Confirm the paid AI requests')
        fireEvent.click(screen.getByLabelText(/I authorize paid AI requests/))
        expect((screen.getByRole('button',{name:'Prepare replacement'}) as HTMLButtonElement).disabled).toBe(false)
    })
    it('requires reviewing a saved preview before applying',async () => {
        const fetchMock=install();await openAndSelect()
        fireEvent.click(screen.getByRole('button',{name:/#7/}))
        expect((await screen.findByRole('button',{name:'Apply replacement'}) as HTMLButtonElement).disabled).toBe(true)
        fireEvent.click(screen.getByLabelText(/I reviewed the preview/))
        fireEvent.click(screen.getByRole('button',{name:'Apply replacement'}))
        await waitFor(()=>expect(fetchMock.mock.calls.some(([url,init])=>String(url).endsWith('/7/apply') && init?.method==='POST')).toBe(true))
    })
    it('shows missing worker configuration instead of silently falling back',async () => {
        install({enabled:false,editions});await openAndSelect()
        expect(screen.getByRole('status').textContent).toContain('not configured')
        expect((screen.getByRole('button',{name:'Prepare replacement'}) as HTMLButtonElement).disabled).toBe(true)
    })
    it('can inspect extraction without a worker or any write request',async () => {
        const fetchMock=install({enabled:false,editions});await openAndSelect()
        fireEvent.click(screen.getByRole('button',{name:'Inspect extraction (read-only)'}))
        await screen.findByText('Edition #1: 1 review hint(s) across 2 sentences')
        expect(screen.getAllByText('Review the preceding sentence.')).toHaveLength(2)
        expect(fetchMock.mock.calls.every(([,init])=>!init?.method || init.method==='GET')).toBe(true)
    })
    it('explains missing edition and extraction selections next to the button',async () => {
        install();await openAndSelect()
        fireEvent.change(screen.getByLabelText('Reprocess other edition'),{target:{value:''}})
        expect(screen.getByRole('status').textContent).toContain('Choose both editions')
        fireEvent.change(screen.getByLabelText('Reprocess other edition'),{target:{value:'2'}})
        fireEvent.change(screen.getByLabelText('Reprocessing operation'),{target:{value:'extraction'}})
        expect(screen.getByRole('status').textContent).toContain('Select at least one uploaded edition')
    })
    it('does not confuse a history error with an unavailable worker',async () => {
        const installed=install();const original=installed.getMockImplementation()!
        installed.mockImplementation(async (url,init) => String(url).endsWith('/reprocess')
            ? new Response('History unavailable',{status:503}) : original(url,init))
        await openAndSelect()
        await screen.findByText('History unavailable')
        expect((screen.getByRole('button',{name:'Prepare replacement'}) as HTMLButtonElement).disabled).toBe(false)
        expect(screen.getByRole('status').textContent).toContain('Ready to prepare a preview')
    })
})
