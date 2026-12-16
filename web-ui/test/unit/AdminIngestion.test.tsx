import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import AdminIngestionPage from '../../src/pages/AdminIngestion'

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  })
}

const defaultHistory = [
  {
    id: 42,
    status: 'FAILED',
    step: 'failed',
    message: 'Ingestion failed',
    error: 'Provider unavailable',
    workTitle: 'Ithaca',
    lang: 'el',
    fileSpec: 'file:/tmp/ithaca.epub',
    year: 1911,
    author: 'Constantine Cavafy',
    description: 'A short poem.',
    publisher: 'Archive Press',
    translator: 'Original edition',
    originalLang: 'el',
    workId: null,
    editionId: null,
    chapters: 1,
    paragraphs: 6,
    sentences: 15,
    createdAt: '2026-09-07T20:45:16Z',
    startedAt: '2026-09-07T20:45:17Z',
    finishedAt: '2026-09-07T20:45:18Z',
  },
]

function installFetchMock(history: unknown = defaultHistory) {
  const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input)
    if (url === '/api/catalog/books') {
      return jsonResponse([
        {
          workId: 4,
          title: 'Existing Book',
          author: 'Existing Author',
          description: 'Existing description',
          year: 1901,
          langs: ['en', 'de'],
          originalLang: 'en',
        },
      ])
    }
    if (url === '/api/auth/csrf') {
      return jsonResponse({
        parameterName: '_csrf',
        headerName: 'X-CSRF-TOKEN',
        token: 'test-csrf-token',
      })
    }
    if (url === '/api/admin/ingest/literary-models') {
      return jsonResponse({
        provider: 'openai',
        defaultModel: 'gpt-4o-mini',
        models: ['gpt-4.1', 'gpt-4.1-mini', 'gpt-4o', 'gpt-4o-mini'],
        live: true,
        warning: null,
      })
    }
    if (url === '/api/admin/ingest/jobs/upload') {
      return jsonResponse({ jobId: 7, status: 'PENDING', statusUrl: '/api/admin/ingest/jobs/7' }, 202)
    }
    if (url === '/api/admin/ingest/jobs/generate-literary') {
      return jsonResponse({ jobId: 9, status: 'PENDING', statusUrl: '/api/admin/ingest/jobs/9' }, 202)
    }
    if (url === '/api/admin/ingest/jobs/generate-literary/estimate') {
      return jsonResponse({
        sourceCharacters: 76384,
        sourceWords: 13332,
        sourceParagraphs: 1898,
        translationBatches: 172,
        estimatedInputTokens: 48750,
        estimatedOutputTokens: 39783,
        estimatedMinutes: 8,
        withinSourceLimit: true,
        summary: '13,332 words, about 48,750 input tokens, 172 AI requests, roughly 8 minutes',
        warning: '',
      })
    }
    if (url === '/api/admin/ingest/jobs?limit=50') {
      return jsonResponse(history)
    }
    if (url === '/api/admin/ingest/jobs/42/retry') {
      return jsonResponse({ jobId: 43, status: 'PENDING', statusUrl: '/api/admin/ingest/jobs/43' }, 202)
    }
    if (url === '/api/admin/ingest/jobs/50/retry') {
      return jsonResponse({ jobId: 51, status: 'PENDING', statusUrl: '/api/admin/ingest/jobs/51' }, 202)
    }
    if (url === '/api/admin/ingest/jobs/43') {
      return jsonResponse({
        id: 43,
        status: 'SUCCEEDED',
        step: 'done',
        message: 'Retried',
        error: null,
        workTitle: 'Ithaca',
        lang: 'el',
        fileSpec: 'file:/tmp/ithaca.epub',
        workId: 10,
        editionId: 20,
        chapters: 1,
        paragraphs: 6,
        sentences: 15,
      })
    }
    if (url === '/api/admin/ingest/jobs/51') {
      return jsonResponse({
        id: 51,
        status: 'SUCCEEDED',
        step: 'done',
        message: 'Regenerated',
        error: null,
        workTitle: 'Generated Story',
        lang: 'en',
        fileSpec: 'ai-literary://el/en/Generated Story',
        workId: 5,
        editionId: 6,
        chapters: 1,
        paragraphs: 2,
        sentences: 3,
      })
    }
    if (url === '/api/admin/ingest/jobs/7') {
      return jsonResponse({
        id: 7,
        status: 'SUCCEEDED',
        step: 'done',
        message: 'Imported',
        error: null,
        workTitle: 'Plain Book',
        lang: 'de',
        fileSpec: 'file:/tmp/plain-book.epub',
        workId: 4,
        editionId: 8,
        chapters: 1,
        paragraphs: 2,
        sentences: 3,
      })
    }
    if (url === '/api/admin/ingest/jobs/9') {
      return jsonResponse({
        id: 9,
        status: 'SUCCEEDED',
        step: 'done',
        message: 'Generated',
        error: null,
        workTitle: 'Existing Book',
        lang: 'fr',
        fileSpec: 'ai-literary://en/fr/Existing Book',
        workId: 4,
        editionId: 11,
        chapters: 1,
        paragraphs: 2,
        sentences: 4,
      })
    }
    throw new Error(`Unexpected fetch: ${url}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

function submitForm() {
  const submit = screen.getByRole('button', { name: /^Start ingestion$/i })
  const form = submit.closest('form')
  if (!form) throw new Error('Start ingestion button is not inside a form')
  fireEvent.submit(form)
}

describe('AdminIngestionPage', () => {
  it('uses a saved original and generates an A2/B1 Greek left edition without uploading again', async () => {
    const fetchMock = installFetchMock()
    render(<AdminIngestionPage />)
    await screen.findByText('Existing Book')
    fireEvent.change(screen.getByLabelText(/^Existing work$/i), {target: {value: '4'}})
    fireEvent.click(screen.getByRole('button', {name: 'Saved edition'}))
    fireEvent.click(screen.getByRole('button', {name: 'Add another translation'}))
    fireEvent.change(screen.getByLabelText('Target edition language'), {target: {value: 'el'}})
    fireEvent.change(screen.getByLabelText('Reading level'), {target: {value: 'A2/B1'}})
    expect((screen.getByLabelText('Import dictionary entries for this AI edition') as HTMLInputElement).checked).toBe(false)
    fireEvent.click(screen.getByLabelText('Import dictionary entries for this AI edition'))
    fireEvent.click(screen.getByRole('button', {name: 'Swap reading sides'}))
    expect((within(screen.getByRole('article', {name: 'Edition 1'})).getByLabelText('Target edition language') as HTMLInputElement).value).toBe('el')
    fireEvent.click(screen.getByRole('button', {name: 'Estimate size and time'}))
    await screen.findByText(/13,332 words, about/)
    submitForm()
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => String(input) === '/api/admin/ingest/jobs/generate-literary')).toBe(true))
    for (const endpoint of ['generate-literary', 'generate-literary/estimate']) {
      const call = fetchMock.mock.calls.find(([input]) => String(input) === `/api/admin/ingest/jobs/${endpoint}`)
      expect(JSON.parse(String(call?.[1]?.body))).toMatchObject({sourceLang: 'en', targetLang: 'el', cefrLevel: 'A2/B1'})
    }
    const generated = fetchMock.mock.calls.find(([input]) => String(input) === '/api/admin/ingest/jobs/generate-literary')
    expect(JSON.parse(String(generated?.[1]?.body))).toMatchObject({dictionaryWarmup: true, dictionaryTargetLangs: ['en']})
    expect(fetchMock.mock.calls.filter(([input]) => String(input) === '/api/admin/ingest/jobs/upload')).toHaveLength(0)
    expect((screen.getByLabelText('Original language') as HTMLInputElement).value).toBe('en')
  })

  it('restores CEFR level and translation source from history independently of the original language', async () => {
    installFetchMock([{...defaultHistory[0], workTitle: 'Existing Book', workId: 4, lang: 'el', originalLang: 'de', fileSpec: 'ai-literary://de/el/Existing Book', cefrLevel: 'B1', translator: 'AI adaptation · B1', dictionaryWarmup: true, dictionaryTargetLangs: ['en', 'ru']}])
    render(<AdminIngestionPage />)
    fireEvent.click(await screen.findByRole('button', {name: 'Use metadata'}))
    expect((screen.getByLabelText('Reading level') as HTMLSelectElement).value).toBe('B1')
    expect((screen.getByLabelText('Import dictionary entries for this AI edition') as HTMLInputElement).checked).toBe(true)
    expect((screen.getByLabelText(/^Dictionary translations into/) as HTMLInputElement).value).toBe('en, ru')
    expect((screen.getByLabelText('Translate from') as HTMLSelectElement).value).toBe('de')
    expect((screen.getByLabelText('Original language') as HTMLInputElement).value).toBe('en')
  })

  it('shows application validation instead of silently relying on native required fields', async () => {
    installFetchMock()
    render(<AdminIngestionPage />)

    submitForm()

    expect((await screen.findByRole('alert')).textContent).toContain('Work title is required.')
  })

  it('submits txt uploads with normalized metadata', async () => {
    const fetchMock = installFetchMock()
    render(<AdminIngestionPage />)

    fireEvent.change(screen.getByLabelText(/^Title$/i), { target: { value: 'Plain Book' } })
    fireEvent.change(screen.getByLabelText(/^Author$/i), { target: { value: 'Writer' } })
    fireEvent.change(screen.getByLabelText(/^Original language$/i), { target: { value: 'EN' } })
    fireEvent.change(screen.getByLabelText(/^Publication year$/i), { target: { value: '2026' } })
    fireEvent.change(screen.getByLabelText(/^Description$/i), { target: { value: 'Short description' } })
    fireEvent.change(screen.getByLabelText(/^Language$/i), { target: { value: 'DE' } })
    fireEvent.change(screen.getByLabelText(/^Publisher$/i), { target: { value: 'Press' } })
    fireEvent.change(screen.getByLabelText(/^Translator$/i), { target: { value: 'Translator' } })

    const file = new File(['Chapter 1\n\nHello world.'], 'plain-book.txt', { type: 'text/plain' })
    fireEvent.change(screen.getByLabelText(/^EPUB, TXT, or PDF file$/i), { target: { files: [file] } })
    submitForm()

    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        '/api/admin/ingest/jobs/upload',
        expect.objectContaining({ method: 'POST' })
      )
    })

    const uploadCall = fetchMock.mock.calls.find(([input]) => String(input) === '/api/admin/ingest/jobs/upload')
    expect(uploadCall).toBeDefined()
    const init = uploadCall?.[1] as RequestInit
    expect(init.headers).toBeInstanceOf(Headers)
    expect((init.headers as Headers).get('X-CSRF-TOKEN')).toBe('test-csrf-token')

    const form = init.body as FormData
    expect(form.get('workTitle')).toBe('Plain Book')
    expect(form.get('author')).toBe('Writer')
    expect(form.get('originalLang')).toBe('en')
    expect(form.get('year')).toBe('2026')
    expect(form.get('lang')).toBe('de')
    expect(form.get('publisher')).toBe('Press')
    expect(form.get('translator')).toBe('Translator')
    expect(form.get('description')).toBe('Short description')
    expect(form.get('contentType')).toBe('prose')
    expect(form.get('file')).toBe(file)

    expect(await screen.findByText('SUCCEEDED')).toBeTruthy()
    expect(screen.getByText('3 sentences')).toBeTruthy()
  })

  it('rejects unsupported file extensions before upload', async () => {
    const fetchMock = installFetchMock()
    render(<AdminIngestionPage />)

    fireEvent.change(screen.getByLabelText(/^Title$/i), { target: { value: 'Plain Book' } })
    fireEvent.change(screen.getByLabelText(/^Original language$/i), { target: { value: 'en' } })
    fireEvent.change(screen.getByLabelText(/^Language$/i), { target: { value: 'de' } })
    fireEvent.change(screen.getByLabelText(/^EPUB, TXT, or PDF file$/i), {
      target: { files: [new File(['bad'], 'plain-book.docx', { type: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document' })] },
    })
    submitForm()

    expect(await screen.findByText('Only EPUB, TXT, and PDF files are supported.')).toBeTruthy()
    expect(fetchMock.mock.calls.filter(([input]) => String(input) === '/api/admin/ingest/jobs/upload')).toHaveLength(0)
  })

  it('submits optional AI cleanup settings for a scanned PDF', async () => {
    const fetchMock = installFetchMock()
    render(<AdminIngestionPage />)

    fireEvent.change(screen.getByLabelText(/^Title$/i), { target: { value: 'Scanned Book' } })
    fireEvent.change(screen.getByLabelText(/^Original language$/i), { target: { value: 'el' } })
    fireEvent.change(screen.getByLabelText(/^Language$/i), { target: { value: 'el' } })
    fireEvent.change(screen.getByLabelText(/^EPUB, TXT, or PDF file$/i), {
      target: { files: [new File(['pdf'], 'scan.pdf', { type: 'application/pdf' })] },
    })
    fireEvent.click(screen.getByLabelText(/Clean scanned PDF text with AI/i))
    const cleanupModel = screen.getByLabelText(/Cleanup model/i) as HTMLSelectElement
    await waitFor(() => expect(cleanupModel.options.length).toBeGreaterThan(1))
    fireEvent.change(cleanupModel, { target: { value: 'gpt-4o-mini' } })
    submitForm()

    await waitFor(() => expect(fetchMock.mock.calls.some(
      ([input]) => String(input) === '/api/admin/ingest/jobs/upload'
    )).toBe(true))
    const uploadCall = fetchMock.mock.calls.find(([input]) => String(input) === '/api/admin/ingest/jobs/upload')
    const form = uploadCall?.[1]?.body as FormData
    expect(form.get('ocrCleanup')).toBe('true')
    expect(form.get('ocrCleanupModel')).toBe('gpt-4o-mini')
  })

  it('submits generated literary editions against an existing source language', async () => {
    const fetchMock = installFetchMock()
    render(<AdminIngestionPage />)

    await screen.findByText('Existing Book')
    fireEvent.change(screen.getByLabelText(/^Existing work$/i), { target: { value: '4' } })
    fireEvent.click(screen.getByRole('button', { name: 'AI' }))
    fireEvent.change(screen.getByLabelText(/^Target edition language$/i), { target: { value: 'FR' } })
    fireEvent.change(screen.getByLabelText(/^Publisher$/i), { target: { value: 'Generated Press' } })
    fireEvent.change(screen.getByLabelText(/^Model$/i), { target: { value: 'gpt-4o' } })
    fireEvent.change(screen.getByLabelText(/^Maximum source characters$/i), { target: { value: '25000' } })
    fireEvent.change(screen.getByLabelText(/^Characters per AI request$/i), { target: { value: '1200' } })
    fireEvent.change(screen.getByLabelText(/^Previous-text context$/i), { target: { value: '300' } })

    fireEvent.click(screen.getByRole('button', { name: /^Estimate size and time$/i }))
    expect(await screen.findByText(/13,332 words, about 48,750 input tokens/)).toBeTruthy()
    expect(screen.getByText(/1,898 source passages .* 39,783 output tokens/)).toBeTruthy()
    submitForm()

    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        '/api/admin/ingest/jobs/generate-literary',
        expect.objectContaining({ method: 'POST' })
      )
    })

    const generatedCall = fetchMock.mock.calls.find(([input]) => String(input) === '/api/admin/ingest/jobs/generate-literary')
    expect(generatedCall).toBeDefined()
    const init = generatedCall?.[1] as RequestInit
    expect(init.headers).toBeInstanceOf(Headers)
    expect((init.headers as Headers).get('Content-Type')).toBe('application/json')
    expect((init.headers as Headers).get('X-CSRF-TOKEN')).toBe('test-csrf-token')
    expect(JSON.parse(String(init.body))).toEqual({
      dictionaryWarmup: false,
      workTitle: 'Existing Book',
      sourceLang: 'en',
      targetLang: 'fr',
      year: 1901,
      publisher: 'Generated Press',
      translator: 'AI literary translation',
      bodyOnly: true,
      replaceExisting: true,
      maxSourceChars: 25000,
      chunkMaxChars: 1200,
      contextChars: 300,
      model: 'gpt-4o',
    })
    expect(fetchMock.mock.calls.filter(([input]) => String(input) === '/api/admin/ingest/jobs/upload')).toHaveLength(0)
    expect(await screen.findByText('Generated')).toBeTruthy()
    expect(screen.getByText('4 sentences')).toBeTruthy()
  })

  it('submits one uploaded source with two AI target languages', async () => {
    const fetchMock = installFetchMock()
    render(<AdminIngestionPage />)

    fireEvent.change(screen.getByLabelText(/^Title$/i), { target: { value: 'Three Editions' } })
    fireEvent.change(screen.getByLabelText(/^Original language$/i), { target: { value: 'es' } })
    fireEvent.change(screen.getByLabelText(/^Language$/i), { target: { value: 'es' } })
    fireEvent.change(screen.getByLabelText(/^EPUB, TXT, or PDF file$/i), {
      target: { files: [new File(['I\nPrimera estrofa.'], 'poem.txt', { type: 'text/plain' })] },
    })

    fireEvent.click(screen.getByRole('button', { name: /^Add another translation$/i }))
    fireEvent.click(screen.getByRole('button', { name: /^Add another translation$/i }))
    const aiButtons = screen.getAllByRole('button', { name: /^AI$/i })
    fireEvent.click(aiButtons[1])
    fireEvent.click(aiButtons[2])
    const targetLanguages = screen.getAllByLabelText(/^Target edition language$/i)
    fireEvent.change(targetLanguages[0], { target: { value: 'en' } })
    fireEvent.change(targetLanguages[1], { target: { value: 'ru' } })

    submitForm()

    await waitFor(() => {
      expect(fetchMock.mock.calls.filter(([input]) =>
        String(input) === '/api/admin/ingest/jobs/generate-literary'
      )).toHaveLength(2)
    })
    expect(fetchMock.mock.calls.filter(([input]) =>
      String(input) === '/api/admin/ingest/jobs/upload'
    )).toHaveLength(1)
    const targets = fetchMock.mock.calls
      .filter(([input]) => String(input) === '/api/admin/ingest/jobs/generate-literary')
      .map(call => JSON.parse(String((call[1] as RequestInit).body)).targetLang)
    expect(targets).toEqual(['en', 'ru'])
  })

  it('ingests a draft source before estimating and does not upload it twice', async () => {
    const fetchMock = installFetchMock()
    render(<AdminIngestionPage />)

    fireEvent.change(screen.getByLabelText(/^Title$/i), { target: { value: 'Medea' } })
    fireEvent.change(screen.getByLabelText(/^Original language$/i), { target: { value: 'el' } })
    fireEvent.change(screen.getByLabelText(/^Language$/i), { target: { value: 'el' } })
    fireEvent.change(screen.getByLabelText(/^EPUB, TXT, or PDF file$/i), {
      target: { files: [new File(['ΜΗΔΕΙΑ\nπρώτη γραμμή'], 'medea.txt', { type: 'text/plain' })] },
    })
    fireEvent.click(screen.getByLabelText(/^Play or verse dialogue/i))
    fireEvent.click(screen.getByRole('button', { name: /^Add another translation$/i }))
    const aiButtons = screen.getAllByRole('button', { name: /^AI$/i })
    fireEvent.click(aiButtons[1])
    fireEvent.change(screen.getByLabelText(/^Target edition language$/i), { target: { value: 'ru' } })

    fireEvent.click(screen.getByRole('button', { name: /^Estimate size and time$/i }))

    expect(await screen.findByText(/13,332 words, about 48,750 input tokens/)).toBeTruthy()
    const uploadCall = fetchMock.mock.calls.find(([input]) => String(input) === '/api/admin/ingest/jobs/upload')
    const uploadForm = uploadCall?.[1]?.body as FormData
    expect(uploadForm.get('dictionaryWarmup')).toBe('true')
    expect(uploadForm.getAll('dictionaryTargetLangs')).toEqual(['ru'])
    const calls = fetchMock.mock.calls.map(([input]) => String(input))
    expect(calls.indexOf('/api/admin/ingest/jobs/upload')).toBeLessThan(
      calls.indexOf('/api/admin/ingest/jobs/generate-literary/estimate')
    )

    submitForm()
    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        '/api/admin/ingest/jobs/generate-literary',
        expect.objectContaining({ method: 'POST' })
      )
    })
    expect(fetchMock.mock.calls.filter(([input]) => String(input) === '/api/admin/ingest/jobs/upload')).toHaveLength(1)
  })

  it('loads history automatically and reuses saved metadata', async () => {
    const fetchMock = installFetchMock()
    render(<AdminIngestionPage />)

    expect(await screen.findByText('Ithaca')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: /^Use metadata$/i }))

    expect((screen.getByLabelText(/^Title$/i) as HTMLInputElement).value).toBe('Ithaca')
    expect((screen.getByLabelText(/^Author$/i) as HTMLInputElement).value).toBe('Constantine Cavafy')
    expect((screen.getByLabelText(/^Original language$/i) as HTMLInputElement).value).toBe('el')
    expect((screen.getByLabelText(/^Publication year$/i) as HTMLInputElement).value).toBe('1911')
    expect((screen.getByLabelText(/^Description$/i) as HTMLTextAreaElement).value).toBe('A short poem.')
    expect((screen.getByLabelText(/^Language$/i) as HTMLInputElement).value).toBe('el')
    expect((screen.getByLabelText(/^Publisher$/i) as HTMLInputElement).value).toBe('Archive Press')
    expect((screen.getByLabelText(/^Translator$/i) as HTMLInputElement).value).toBe('Original edition')
    expect(fetchMock).toHaveBeenCalledWith('/api/admin/ingest/jobs?limit=50')
  })

  it('retries failed history jobs as new jobs', async () => {
    const fetchMock = installFetchMock()
    render(<AdminIngestionPage />)

    expect(await screen.findByText('Provider unavailable')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: /^Retry$/i }))

    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        '/api/admin/ingest/jobs/42/retry',
        expect.objectContaining({
          method: 'POST',
        })
      )
    })
    expect(await screen.findByText('Retry queued')).toBeTruthy()
  })

  it('regenerates successful AI history jobs', async () => {
    const fetchMock = installFetchMock([
      {
        id: 50,
        status: 'SUCCEEDED',
        step: 'done',
        message: 'Generated',
        error: null,
        workTitle: 'Generated Story',
        lang: 'en',
        fileSpec: 'ai-literary://el/en/Generated Story',
        year: 1911,
        author: null,
        description: null,
        publisher: 'Generated Press',
        translator: 'AI literary translation',
        originalLang: 'el',
        bodyOnly: true,
        replaceExisting: true,
        maxSourceChars: 25000,
        chunkMaxChars: 1200,
        contextChars: 300,
        model: 'gpt-4o',
        workId: 5,
        editionId: 6,
        chapters: 1,
        paragraphs: 2,
        sentences: 3,
      },
    ])
    render(<AdminIngestionPage />)

    expect(await screen.findByText('Generated Story')).toBeTruthy()
    expect(screen.getByText('model gpt-4o')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: /^Regenerate$/i }))

    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        '/api/admin/ingest/jobs/50/retry',
        expect.objectContaining({
          method: 'POST',
        })
      )
    })
  })

  it('restores author and description from the catalog for generated-job metadata', async () => {
    installFetchMock([{
      id: 60,
      status: 'SUCCEEDED',
      workTitle: 'Existing Book',
      lang: 'fr',
      fileSpec: 'ai-literary://en/fr/Existing Book',
      author: null,
      description: null,
      originalLang: 'en',
      workId: 4,
      editionId: 12,
      chapters: 1,
      paragraphs: 2,
      sentences: 3,
    }])
    render(<AdminIngestionPage />)

    expect(await screen.findByText('AI from EN')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: /^Use metadata$/i }))

    expect((screen.getByLabelText(/^Author$/i) as HTMLInputElement).value).toBe('Existing Author')
    expect((screen.getByLabelText(/^Description$/i) as HTMLTextAreaElement).value).toBe('Existing description')
  })
})
