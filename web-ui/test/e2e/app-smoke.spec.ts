import { expect, test, type Route } from '@playwright/test'

const catalog = [
  {
    workId: 101,
    title: 'Smoke Book',
    author: 'CI Author',
    description: 'A browser smoke-test fixture.',
    year: 2026,
    langs: ['en', 'de'],
    originalLang: 'en',
    editionMeta: {
      en: { aiGenerated: false },
      de: { aiGenerated: true, format: 'ai-literary', translator: 'AI literary translation' },
    },
  },
]

async function fulfillJson(route: Route, body: unknown, status = 200) {
  await route.fulfill({
    status,
    contentType: 'application/json',
    body: JSON.stringify(body),
  })
}

test.beforeEach(async ({ page }) => {
    const savedVocabulary: unknown[] = []
    const savedPreferences: Record<string, unknown> = {}
    let savedProgress: unknown = null
  await page.route('**/api/me', route => fulfillJson(route, {
    authenticated: true,
    user: {
      id: 1,
      email: 'admin@example.test',
      displayName: 'Admin',
      roles: ['USER', 'ADMIN'],
    },
  }))
  await page.route('**/api/auth/csrf', route => fulfillJson(route, {
    parameterName: '_csrf',
    headerName: 'X-CSRF-TOKEN',
    token: 'test-csrf-token',
  }))
  await page.route('**/api/auth/providers', route => fulfillJson(route, { google: true }))
  await page.route('**/api/catalog/books', route => fulfillJson(route, catalog))
  await page.route('**/api/reader/front-matter?**', route => fulfillJson(route, {
    bookId: '101',
    src: 'en',
    tgt: 'de',
    left: [],
    right: [],
  }))
  await page.route('**/api/reader/pages?**', route => fulfillJson(route, {
    bookId: '101',
    src: 'en',
    tgt: 'de',
    title: 'Smoke Book',
    author: 'CI Author',
    description: 'A browser smoke-test fixture.',
    page: 0,
    size: 20,
    totalSrc: 2,
    totalTgt: 2,
    targetAiGenerated: true,
    left: [
      { id: 1, text: `Hello world. ${'This source passage is deliberately longer. '.repeat(18)}`, chapterId: 11, chapterTitle: 'Chapter 1' },
      { id: 3, text: 'The next source passage.' },
    ],
    right: [
      { id: 2, text: 'Hallo Welt.', chapterId: 12, chapterTitle: 'Kapitel 1' },
      { id: 4, text: 'Der nächste Zielabschnitt.' },
    ],
    alignments: [
      { leftId: 1, rightId: 2, score: 0.99 },
      { leftId: 3, rightId: 4, score: 0.99 },
    ],
  }))
  await page.route('**/api/translate/sentence', route => fulfillJson(route, { translated: 'Hallo Welt.' }))
  await page.route('**/api/translate/literary', route => fulfillJson(route, { translated: 'Natural Hallo Welt.' }))
  await page.route('**/api/translate/word', route => fulfillJson(route, {
    dictionary: false,
    aiGenerated: true,
    translated: 'long\nBase form: long\nPart of speech: adjective\nSelected form: comparative',
    lemma: 'long',
    baseSurface: 'long',
    partOfSpeech: 'adjective',
    gender: '',
    formTags: ['comparative'],
    translations: ['long'],
    definitions: [],
    examples: [],
    entries: [],
    sourceName: 'AI contextual analysis',
  }))
  await page.route('**/api/translate/explain', route => fulfillJson(route, { explanation: 'A short explanation.' }))
  await page.route('**/api/user/vocabulary', async route => {
    if (route.request().method() === 'POST') {
      const body = JSON.parse(route.request().postData() ?? '{}')
      const saved = {
        ...body,
        id: 'saved-1',
        normalizedText: String(body.text ?? '').toLowerCase(),
        createdAt: Date.now(),
        updatedAt: Date.now(),
        review: {
          status: 'new',
          dueAt: Date.now(),
          intervalDays: 0,
          ease: 2.5,
          reviewCount: 0,
        },
      }
      savedVocabulary.unshift(saved)
      await fulfillJson(route, saved)
      return
    }
    await fulfillJson(route, savedVocabulary)
  })
  await page.route('**/api/user/preferences', route => fulfillJson(route, savedPreferences))
  await page.route('**/api/user/preferences/**', async route => {
    const key = decodeURIComponent(new URL(route.request().url()).pathname.split('/').pop() ?? '')
    const body = JSON.parse(route.request().postData() ?? '{}') as { value?: unknown }
    savedPreferences[key] = body.value
    await fulfillJson(route, body.value ?? null)
  })
  await page.route('**/api/user/reader-progress/recent?**', route => {
    if (!savedProgress) {
      return fulfillJson(route, [])
    }
    const progress = savedProgress as {bookId?: string; source?: string; target?: string; page?: number; size?: number}
    if (!progress.bookId || !progress.source || !progress.target) {
      return fulfillJson(route, [])
    }
    return fulfillJson(route, [progress])
  })
  await page.route('**/api/user/reader-progress?**', route => {
    if (!savedProgress) {
      return route.fulfill({ status: 404, contentType: 'application/json', body: '{}' })
    }
    return fulfillJson(route, savedProgress)
  })
  await page.route('**/api/user/reader-progress', async route => {
    savedProgress = JSON.parse(route.request().postData() ?? '{}')
    await fulfillJson(route, savedProgress)
  })
  await page.route('**/api/admin/metrics/overview', route => fulfillJson(route, {
    registeredUsers: 1,
    activeUsersToday: 1,
    activeUsers7d: 1,
    translationCallsToday: 4,
    translationFailuresToday: 0,
    translationFailureRateToday: 0,
    cacheHitRateToday: 50,
    ingestionRunning: 0,
    ingestionFailedToday: 0,
    translationP95LatencyMs: 123,
    topLanguagePair: 'EN -> DE',
  }))
  await page.route('**/api/admin/metrics/usage/daily?**', route => fulfillJson(route, [
    { day: '2026-09-11', value: 2 },
  ]))
  await page.route('**/api/admin/metrics/users', route => fulfillJson(route, [
    { day: '2026-09-11', value: 1 },
  ]))
  await page.route('**/api/admin/metrics/translations/daily', route => fulfillJson(route, [
    { day: '2026-09-11', value: 4 },
  ]))
  await page.route('**/api/admin/metrics/translations/operations', route => fulfillJson(route, [
    { operation: 'word', calls: 2, failures: 0, p95_latency_ms: 80 },
  ]))
  await page.route('**/api/admin/metrics/translations/providers', route => fulfillJson(route, [
    { label: 'OpenAI', calls: 4, failures: 0, p95_latency_ms: 123 },
  ]))
  await page.route('**/api/admin/metrics/books', route => fulfillJson(route, [
    { label: 'Smoke Book', value: 2 },
  ]))
  await page.route('**/api/admin/metrics/language-pairs', route => fulfillJson(route, [
    { label: 'EN -> DE', value: 4 },
  ]))
  await page.route('**/api/admin/metrics/reviews', route => fulfillJson(route, [
    { label: 'known', value: 1 },
  ]))
  await page.route('**/api/admin/metrics/ingestion', route => fulfillJson(route, {
    byStatus: [{ label: 'SUCCEEDED', value: 1 }],
    averageDurationSeconds: 12,
    recent: [],
  }))
  await page.route('**/api/admin/metrics/errors', route => fulfillJson(route, []))
  await page.route('**/api/admin/metrics/system', route => fulfillJson(route, {
    database: 'ok',
    providerFailures: 0,
    rawEventRetentionDays: 90,
    dailyAggregateRetentionDays: 730,
  }))
  await page.route('**/api/admin/tokens', route => fulfillJson(route, []))
  await page.route(/\/api\/admin\/ingest\/jobs\?limit=50$/, route => fulfillJson(route, []))
  await page.route('**/api/admin/ingest/literary-models', route => fulfillJson(route, {
    provider: 'openai',
    defaultModel: 'gpt-4o-mini',
    models: ['gpt-4o-mini', 'gpt-5-mini'],
    live: true,
    warning: null,
  }))
})

test('Jackets preserves multiple edition pairs and language filters', async ({ page }) => {
  await page.route('**/api/catalog/books', route => fulfillJson(route, [
    { ...catalog[0], langs: ['en', 'de', 'ru'] },
    { ...catalog[0], workId: 102, title: 'Another Work', originalLang: 'es', langs: ['es', 'en'] },
  ]))
  await page.goto('/')
  await expect(page.locator('.library-work')).toHaveCount(2)
  await expect(page.getByRole('link', { name: 'English / German AI' })).toBeVisible()
  await expect(page.getByRole('link', { name: 'English / Russian' })).toHaveAttribute('href', '/reader?bookId=101&src=en&tgt=ru')
  await page.getByLabel('Alongside language', { exact: true }).selectOption('ru')
  await expect(page.locator('.library-work')).toHaveCount(1)
  await expect(page.getByRole('link', { name: 'English / German AI' })).toHaveCount(0)
  await page.getByRole('button', { name: 'Reset filters' }).click()
  await expect(page.locator('.library-work')).toHaveCount(2)
})

test('About panels keep comfortable content padding', async ({ page }) => {
  for (const width of [1360, 800, 390, 320]) {
    await page.setViewportSize({ width, height: 900 })
    await page.goto('/about')
    const pipeline = page.locator('.about-section.surface-panel')
    await expect(pipeline).toBeVisible()
    const insets = await pipeline.evaluate(el => {
      const outer = el.getBoundingClientRect()
      const inner = el.querySelector('.about-section-heading')!.getBoundingClientRect()
      return { left: inner.left - outer.left, right: parseFloat(getComputedStyle(el).paddingRight) }
    })
    expect(insets.left).toBeGreaterThanOrEqual(20)
    expect(insets.right).toBeGreaterThanOrEqual(20)
    if (width === 1360) await page.screenshot({ path: '/tmp/mlr-about-refined.png', fullPage: true })
    expect(await page.locator('.about-tech-note').first().evaluate(el => parseFloat(getComputedStyle(el).paddingLeft))).toBeGreaterThanOrEqual(20)
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  }
})

test('long edition lists scroll without shrinking the pair labels', async ({ page }) => {
  await page.route('**/api/catalog/books', route => fulfillJson(route, [
    { ...catalog[0], langs: ['en', 'de', 'ru', 'el', 'es', 'fr', 'it', 'pt', 'nl'] },
  ]))
  for (const width of [1360, 390]) {
    await page.setViewportSize({ width, height: 900 })
    await page.goto('/')
    const pairs = page.getByRole('group', { name: 'Reading pairs for Smoke Book' })
    await expect(pairs.getByRole('link')).toHaveCount(8)
    expect(await pairs.evaluate(el => el.scrollHeight > el.clientHeight)).toBe(true)
    await expect(pairs.getByRole('link').first()).toHaveCSS('font-size', '15px')
    await expect(page.getByLabel('Alongside language', { exact: true })).toHaveCSS('font-size', '15px')
    await pairs.getByRole('link').last().focus()
    expect(await pairs.evaluate(el => el.scrollTop)).toBeGreaterThan(0)
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  }
})

test('reader uses alignment-aware page totals instead of dividing the sentence count', async ({ page }) => {
  await page.route('**/api/reader/pages?**', route => {
    const params = new URL(route.request().url()).searchParams
    const currentPage = Number(params.get('page'))
    return fulfillJson(route, {
      bookId: '101', src: 'en', tgt: 'de', title: 'Smoke Book', page: currentPage, size: 20,
      totalSrc: 41, totalTgt: 40, totalPages: 2, sourceOffset: currentPage === 0 ? 0 : 21,
      left: [{ id: currentPage + 1, text: currentPage === 0 ? 'Complete quotation and attribution.' : 'Final page.' }],
      right: [{ id: 100 + currentPage, text: 'Complete counterpart.' }],
      alignments: [{ leftId: currentPage + 1, rightId: 100 + currentPage, score: 1 }],
    })
  })
  await page.goto('/reader?bookId=101&src=en&tgt=de')
  await expect(page.getByText('Page 1 / 2', { exact: true }).first()).toBeVisible()
  await page.getByRole('button', { name: 'Next', exact: true }).click()
  await expect(page.getByText('Page 2 / 2', { exact: true }).first()).toBeVisible()
  await expect(page.getByRole('button', { name: 'Next', exact: true })).toBeDisabled()
  await page.getByLabel('Page number').fill('3')
  await page.getByRole('button', { name: 'Go', exact: true }).click()
  await expect(page.getByText('Page 2 / 2', { exact: true }).first()).toBeVisible()
})

test('pagination reveals the new text after loading, including jumps and page size changes', async ({ page }) => {
  await page.route('**/api/reader/pages?**', async route => {
    const params = new URL(route.request().url()).searchParams
    const currentPage = Number(params.get('page'))
    const size = Number(params.get('size'))
    const offset = currentPage * size
    await fulfillJson(route, {
      bookId: '101', src: 'en', tgt: 'de', title: 'Smoke Book', page: currentPage, size,
      totalSrc: 60, totalTgt: 60,
      left: Array.from({ length: size }, (_, i) => ({ id: offset + i + 1, text: `Passage ${offset + i + 1}. ${'A lengthy paragraph of source text. '.repeat(12)}` })),
      right: Array.from({ length: size }, (_, i) => ({ id: 1000 + offset + i + 1, text: `Translation ${offset + i + 1}.` })),
      alignments: Array.from({ length: size }, (_, i) => ({ leftId: offset + i + 1, rightId: 1000 + offset + i + 1, score: .99 })),
    })
  })
  await page.goto('/reader?bookId=101&src=en&tgt=de')
  await expect(page.locator('[data-sentence-id="1"]')).toBeVisible()
  expect(await page.evaluate(() => scrollY)).toBe(0)
  await page.getByRole('checkbox', { name: 'Align passages' }).check()
  const expectStart = async (id: number) => {
    const first = page.locator(`[data-sentence-id="${id}"]`)
    await expect(first).toBeVisible()
    await expect.poll(() => first.evaluate(el => {
      const top = el.getBoundingClientRect().top
      return top >= 0 && top < 80
    })).toBe(true)
  }
  await page.getByRole('button', { name: 'Next', exact: true }).click()
  await expectStart(21)
  await page.getByRole('button', { name: 'Prev', exact: true }).click()
  await expectStart(1)
  await page.setViewportSize({ width: 390, height: 844 })
  await page.getByLabel('Page number').fill('3')
  await page.getByRole('button', { name: 'Go', exact: true }).click()
  await expectStart(41)
  await page.getByLabel('Sentences / page', { exact: true }).selectOption('50')
  await expectStart(1)
  const select = page.getByLabel('Sentences / page', { exact: true })
  await expect(select).toHaveValue('50')
  expect(await select.evaluate(el => parseFloat(getComputedStyle(el).paddingRight))).toBeGreaterThanOrEqual(32)
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
})

test('profile has balanced insets even with a long name and email', async ({ page }) => {
  await page.route('**/api/me', route => fulfillJson(route, {
    authenticated: true,
    user: { id: 2, email: 'a.very.long.reader.email.address@example.test', displayName: 'Alex · demo reader', roles: ['USER'] },
  }))
  for (const width of [1360, 390, 320]) {
    await page.setViewportSize({ width, height: 900 })
    await page.goto('/profile')
    await expect(page.getByRole('heading', { name: 'Alex · demo reader' })).toBeVisible()
    const insets = await page.locator('.profile-hero').evaluate(hero => {
      const rect = hero.getBoundingClientRect()
      const heading = hero.querySelector('h2')!.getBoundingClientRect()
      const avatar = hero.querySelector('.profile-avatar')!.getBoundingClientRect()
      const style = getComputedStyle(hero)
      return { left: heading.left - rect.left, right: rect.right - avatar.right, paddingLeft: parseFloat(style.paddingLeft), paddingRight: parseFloat(style.paddingRight) }
    })
    expect(insets.left).toBeGreaterThanOrEqual(24)
    expect(insets.right).toBeGreaterThanOrEqual(24)
    expect(insets.paddingLeft).toBe(insets.paddingRight)
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  }
})

test('reading typography persists and recalculates aligned passages', async ({ page }) => {
  await page.goto('/reader?bookId=101&src=en&tgt=de')
  await expect(page.locator('[data-sentence-id="1"]')).toBeVisible()
  await page.getByRole('checkbox', { name: 'Align passages' }).check()
  await page.getByRole('button', { name: 'Aa · Reading type' }).click()
  await page.getByLabel('Typeface', { exact: true }).selectOption('sans')
  await page.getByLabel('Reading text size').fill('25')
  await expect(page.locator('.reader-pane .select-text').first()).toHaveCSS('font-size', '25px')
  // Padding aligns the text baseline, not the padded paragraph's bounding box.
  await expect.poll(() => page.evaluate(() => {
    const top = (id: number) => {
      const node = document.querySelector(`[data-sentence-id="${id}"]`)!
      return node.getBoundingClientRect().top + parseFloat(getComputedStyle(node).paddingTop)
    }
    return Math.abs(top(3) - top(4))
  })).toBeLessThan(2)
  await page.reload()
  await page.getByRole('button', { name: 'Aa · Reading type' }).click()
  await expect(page.getByLabel('Typeface', { exact: true })).toHaveValue('sans')
  await expect(page.getByLabel('Reading text size')).toHaveValue('25')
  await page.setViewportSize({ width: 390, height: 844 })
  await page.getByLabel('Reading text size').fill('14')
  await expect(page.locator('.reader-pane .select-text').first()).toHaveCSS('font-size', '14px')
  await page.getByText('Reading options', { exact: true }).click()
  await page.getByRole('button', { name: 'Split', exact: true }).click()
  await expect(page.locator('.reader-pane .select-text').first()).toHaveCSS('font-size', '14px')
  await page.reload()
  await page.getByRole('button', { name: 'Aa · Reading type' }).click()
  await expect(page.getByLabel('Reading text size')).toHaveValue('14')
  await expect(page.locator('.reader-pane .select-text').first()).toHaveCSS('font-size', '14px')
})

test('Jackets routes fit a narrow mobile viewport in dark mode', async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 900 })
  await page.addInitScript(() => localStorage.setItem('mlr:theme', 'dark'))
  for (const [path, selector] of [
    ['/', '.library-work'],
    ['/reader?bookId=101&src=en&tgt=de', '[data-sentence-id="1"]'],
    ['/profile', '.profile-avatar'],
    ['/vocabulary', 'h2'],
    ['/about', '.about-hero'],
    ['/admin', 'table'],
    ['/admin/ingest', 'input[type="file"]'],
  ]) {
    await page.goto(path)
    await expect(page.locator(selector).first()).toBeVisible()
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), { message: `No overflow on ${path}` }).toBe(true)
  }
})

test('login offers Google while reading remains optional', async ({ page }) => {
  await page.route('**/api/me', route => fulfillJson(route, {
    authenticated: false,
    user: null,
  }))

  await page.goto('/login?next=%2Fadmin%2Fingest')

  await expect(page.getByRole('link', { name: 'Continue with Google' }))
    .toHaveAttribute('href', '/api/auth/oauth2/google?next=%2Fadmin%2Fingest')
  await expect(page.getByRole('link', { name: 'Continue without an account' })).toBeVisible()
  await expect(page.getByLabel('Email')).toBeVisible()
})

test('catalog to reader lookup save to vocabulary', async ({ page }) => {
  await page.goto('/')

  await expect(page.getByText('Smoke Book').first()).toBeVisible()
  await page.getByRole('link', { name: 'English / German AI' }).click()
  await expect(page).toHaveURL(/\/reader\?bookId=101&src=en&tgt=de/)
  await expect(page).toHaveTitle('MLR — Smoke Book')
  await expect(page.getByText('Alongside (DE - AI)')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Next' })).toBeDisabled()
  await expect(page.getByText('Page 1 / 1').first()).toBeVisible()
  await expect(page.getByRole('checkbox', { name: 'Jump to match' })).not.toBeChecked()
  await expect(page.getByRole('checkbox', { name: 'Align passages' })).not.toBeChecked()
  await page.getByText('Reading options', { exact: true }).click()
  await expect(page.getByRole('button', { name: 'Stack' })).toHaveAttribute('aria-pressed', 'true')
  await page.getByRole('button', { name: 'Split' }).click()
  await expect(page.locator('.reader-pane-grid-mobile-split')).toBeVisible()
  await page.getByRole('checkbox', { name: 'Align passages' }).check()
  await expect.poll(() => page.locator('[data-sentence-id="4"]').evaluate(element => (
    Number.parseFloat((element as HTMLElement).style.paddingTop || '0')
  ))).toBeGreaterThan(0)
  await expect(page.locator('[data-sentence-id="1"]')).toContainText('Hello world.')
  await page.locator('[data-sentence-id="1"]').click()
  await expect(page.locator('[data-sentence-id="2"]')).toHaveClass(/right-sentence-highlight/)

  await page.locator('[data-sentence-id="1"]').evaluate(node => {
    const range = document.createRange()
    range.selectNodeContents(node)
    const selection = window.getSelection()
    selection?.removeAllRanges()
    selection?.addRange(range)
    node.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, clientX: 120, clientY: 120 }))
  })

  await page.getByRole('button', { name: 'Literal' }).click()
  await expect(page.getByText('Hallo Welt.').first()).toBeVisible()
  await page.getByRole('button', { name: 'Save' }).click()
  await expect(page.getByText('Sentence saved for review.')).toBeVisible()

  await page.getByRole('link', { name: 'Profile' }).click()
  await page.getByRole('link', { name: 'Vocabulary' }).click()
  await expect(page).toHaveURL(/\/vocabulary/)
  await expect(page.getByRole('heading', { name: 'Saved items' })).toBeVisible()
  await expect(page.getByText('Hello world.').first()).toBeVisible()
  await expect(page.getByText(/EN\s+.+\s+DE/).first()).toBeVisible()
})

test.describe('touch reader', () => {
  test.use({ hasTouch: true, viewport: { width: 390, height: 844 } })

  test('edition controls stay separate and fit narrow screens', async ({ page }) => {
    await page.goto('/reader?bookId=101&src=en&tgt=de')
    const swap = page.getByRole('button', { name: 'Swap sides', exact: true })
    const type = page.getByRole('button', { name: 'Aa · Reading type', exact: true })
    for (const width of [320, 390, 520, 768]) {
      await page.setViewportSize({ width, height: 844 })
      await expect(swap).toBeVisible()
      await expect(type).toBeVisible()
      const a = (await swap.boundingBox())!
      const b = (await type.boundingBox())!
      expect(a.x + a.width <= b.x || b.x + b.width <= a.x ||
        a.y + a.height <= b.y || b.y + b.height <= a.y).toBe(true)
      for (const label of ['Reading work', 'Reading language', 'Reading translation']) {
        const bounds = (await page.getByRole('combobox', { name: label, exact: true }).boundingBox())!
        expect(bounds.x).toBeGreaterThanOrEqual(0)
        expect(bounds.x + bounds.width).toBeLessThanOrEqual(width)
      }
      await type.tap()
      await expect(page.getByRole('combobox', { name: 'Typeface', exact: true })).toBeVisible()
      await type.tap()
    }
  })

  test('taps open word and sentence actions on either pane without native selection', async ({ page }) => {
    let wordRequest: { text?: string; source?: string; target?: string; context?: string } = {}
    let explainRequest: { text?: string } = {}
    page.on('request', request => {
      if (request.url().endsWith('/api/translate/word')) wordRequest = request.postDataJSON()
      if (request.url().endsWith('/api/translate/explain')) explainRequest = request.postDataJSON()
    })
    await page.goto('/reader?bookId=101&src=en&tgt=de')
    const word = page.getByRole('button', { name: 'Look up longer', exact: true }).first()
    await expect(word).toBeVisible()
    await expect(page.getByRole('button', { name: 'Split', exact: true })).not.toBeVisible()
    expect(await word.evaluate(el => {
      const style = getComputedStyle(el)
      return style.getPropertyValue('user-select') || style.getPropertyValue('-webkit-user-select')
    })).toBe('none')
    // macOS WebKit emulation does not implement every iOS-only CSS extension.
    if (await page.evaluate(() => CSS.supports('-webkit-touch-callout', 'none'))) {
      await expect(word).toHaveCSS('-webkit-touch-callout', 'none')
    }
    const paragraph = page.locator('[data-sentence-id="1"]')
    expect(await word.evaluate(el => getComputedStyle(el).fontSize))
      .toBe(await paragraph.evaluate(el => getComputedStyle(el).fontSize))
    await word.tap()
    const dialog = page.getByRole('dialog', { name: 'Text actions' })
    await expect(dialog.getByRole('button', { name: 'Translate', exact: true })).toBeVisible()
    await expect(dialog.getByRole('button', { name: 'Explain', exact: true })).toBeVisible()
    expect(await page.evaluate(() => window.getSelection()?.toString())).toBe('')
    await dialog.getByRole('button', { name: 'Translate', exact: true }).tap()
    await expect(page.getByText('base form: long')).toBeVisible()
    expect(wordRequest.text).toBe('longer')
    expect(wordRequest.context).toContain('Selected sentence: Hello world.')
    await dialog.getByRole('button', { name: 'Close', exact: true }).tap()
    await page.getByRole('button', { name: 'Look up Hallo', exact: true }).tap()
    await dialog.getByRole('button', { name: 'Translate', exact: true }).tap()
    await expect(page.getByText('base form: long')).toBeVisible()
    expect(wordRequest.source).toBe('de')
    expect(wordRequest.target).toBe('en')
    await dialog.getByRole('button', { name: 'Close', exact: true }).tap()
    await page.getByRole('button', { name: 'Look up Hallo', exact: true }).tap()
    await dialog.getByRole('button', { name: 'Whole sentence', exact: true }).tap()
    await expect(dialog.getByRole('button', { name: 'Literal', exact: true })).toBeVisible()
    await expect(dialog.getByRole('button', { name: 'Natural', exact: true })).toBeVisible()
    await dialog.getByRole('button', { name: 'Explain', exact: true }).tap()
    await expect(page.getByText('A short explanation.')).toBeVisible()
    expect(explainRequest.text).toBe('Hallo Welt.')
    await expect.poll(() => dialog.evaluate(el => {
      const rect = el.getBoundingClientRect()
      return rect.left >= 0 && rect.top >= 0 && rect.right <= innerWidth && rect.bottom <= innerHeight
    })).toBe(true)
  })

  test('reading options preserve layout and allow native selection again', async ({ page }) => {
    await page.goto('/reader?bookId=101&src=en&tgt=de')
    await page.getByText('Reading options', { exact: true }).tap()
    const mode = page.getByRole('checkbox', { name: 'Tap words to look up' })
    await expect(mode).toBeChecked()
    await page.getByRole('button', { name: 'Split', exact: true }).tap()
    await expect(page.locator('.reader-pane-grid-mobile-split')).toBeVisible()
    await mode.uncheck()
    await expect(page.locator('.reader-word')).toHaveCount(0)
    expect(await page.locator('.reader-pane .select-text').first().evaluate(el => {
      const style = getComputedStyle(el)
      return style.getPropertyValue('user-select') || style.getPropertyValue('-webkit-user-select')
    })).toBe('text')
    await page.reload()
    await page.getByText('Reading options', { exact: true }).tap()
    await expect(mode).not.toBeChecked()
    await expect(page.getByRole('button', { name: 'Split', exact: true })).toHaveAttribute('aria-pressed', 'true')
    await mode.check()
    await expect(page.getByRole('button', { name: 'Look up Hallo', exact: true })).toBeVisible()
  })

  test('front matter buttons only appear for an edition with front matter', async ({ page }) => {
    await page.goto('/reader?bookId=101&src=en&tgt=de')
    await expect(page.getByRole('button', { name: 'Look up Hallo', exact: true })).toBeVisible()
    await expect(page.getByRole('button', { name: /Show front matter/ })).toHaveCount(0)
    await page.route('**/api/reader/front-matter?**', route => fulfillJson(route, {
      left: [{ id: 900, text: 'Preface to the original.' }], right: [],
    }))
    await page.reload()
    await expect(page.getByRole('button', { name: /Show front matter/ })).toHaveCount(1)
    await page.getByRole('button', { name: /Show front matter/ }).tap()
    await expect(page.getByText('Preface to the original.', { exact: true })).toBeVisible()
    await page.getByRole('button', { name: 'Hide front matter', exact: true }).tap()
    await expect(page.getByText('Preface to the original.', { exact: true })).not.toBeVisible()
  })
})

test('word lookup uses sentence context and saves the base form', async ({ page }) => {
  let wordRequest: {text?: string; context?: string} = {}
  page.on('request', request => {
    if (request.url().endsWith('/api/translate/word')) {
      wordRequest = request.postDataJSON() as {text?: string; context?: string}
    }
  })

  await page.goto('/reader?bookId=101&src=en&tgt=de')
  const sourceSentence = page.locator('[data-sentence-id="1"]')
  await expect(sourceSentence).toContainText('deliberately longer')
  await sourceSentence.evaluate(node => {
    const walker = document.createTreeWalker(node, NodeFilter.SHOW_TEXT)
    let textNode = walker.nextNode()
    while (textNode && !textNode.textContent?.includes('longer')) textNode = walker.nextNode()
    if (!textNode?.textContent) throw new Error('Could not find word in sentence')
    const start = textNode.textContent.indexOf('longer')
    const range = document.createRange()
    range.setStart(textNode, start)
    range.setEnd(textNode, start + 'longer'.length)
    const selection = window.getSelection()
    selection?.removeAllRanges()
    selection?.addRange(range)
    node.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, clientX: 120, clientY: 120 }))
  })

  await page.getByRole('button', { name: 'Translate' }).click()
  await expect(page.getByText('AI word analysis')).toBeVisible()
  await expect(page.getByText('Contextual word analysis')).toBeVisible()
  await expect(page.getByText('base form: long')).toBeVisible()
  await expect(page.getByText('comparative')).toBeVisible()
  await expect(page.getByText('Analysed using the surrounding sentence.')).toHaveCount(0)
  await expect(page.locator('.dictionary-meta-chip').first()).toHaveCSS('font-size', '13px')
  await expect(page.locator('.dictionary-translations .dictionary-chip').first()).toHaveCSS('font-size', '16px')
  for (const width of [1360, 390, 320]) {
    await page.setViewportSize({ width, height: 844 })
    const popup = page.locator('.popover-surface')
    await expect.poll(() => popup.evaluate(el => {
      const r = el.getBoundingClientRect()
      return r.left >= 0 && r.right <= innerWidth && r.top >= 0 && r.bottom <= innerHeight
    })).toBe(true)
    if (width === 390) await page.screenshot({ path: '/tmp/mlr-lookup-refined.png' })
  }
  expect(wordRequest.text).toBe('longer')
  expect(wordRequest.context).toContain('Selected sentence: Hello world.')
  expect(wordRequest.context).toContain('Aligned de passage: Hallo Welt.')
  expect(wordRequest.context).toContain('Selected reading side: left (en)')

  await page.getByRole('button', { name: 'Save' }).click()
  await page.getByRole('link', { name: 'Profile' }).click()
  await page.getByRole('link', { name: 'Vocabulary' }).click()
  await expect(page.getByRole('heading', { name: 'Saved items' })).toBeVisible()
  await expect(page.getByText('long', { exact: true }).first()).toBeVisible()
  await expect(page.getByText(/Selected in the text as\s+longer/)).toBeVisible()
})

test('multi-sentence semantic matches highlight the full target passage', async ({ page }) => {
  await page.route('**/api/reader/pages?**', route => fulfillJson(route, {
    bookId: '101', src: 'en', tgt: 'de', title: 'Grouped match', page: 0, size: 20,
    totalSrc: 1, totalTgt: 3,
    left: [{ id: 1, text: 'The bird was cold, hungry and tired.' }],
    right: [
      { id: 2, text: 'Der Vogel fror.' },
      { id: 3, text: 'Er hatte Hunger.' },
      { id: 4, text: 'Er war müde.' },
    ],
    alignments: [2, 3, 4].map(rightId => ({ leftId: 1, rightId, score: .9, groupId: 'passage-1' })),
  }))
  await page.goto('/reader?bookId=101&src=en&tgt=de')
  await page.locator('[data-sentence-id="1"]').click()
  await expect(page.locator('.right-sentence-highlight')).toHaveCount(3)
})

test('existing pair reprocessing prepares, previews, applies and rolls back explicitly', async ({ page }) => {
  let state = 'READY'
  let submitted: Record<string, unknown> = {}
  const preview = {sourceSentences: 1,targetSentences: 2,sourceMatched: 1,targetMatched: 2,
    samples: [{source: ['The bird was cold and hungry.'],target: ['Der Vogel fror.', 'Er hatte Hunger.'],score: .93}]}
  await page.route('**/api/admin/ingest/reprocess/options', route => fulfillJson(route, {enabled: true,editions: [
    {id: 10,workId: 101,title: 'Smoke Book',lang: 'en',generated: false,fileAvailable: true},
    {id: 20,workId: 101,title: 'Smoke Book',lang: 'de',generated: true,fileAvailable: false},
  ]}))
  await page.route(/\/api\/admin\/ingest\/reprocess$/, route => {
    if (route.request().method() === 'POST') {submitted=route.request().postDataJSON();return fulfillJson(route,{id:5,status:'PENDING'},202)}
    return fulfillJson(route,[])
  })
  await page.route('**/api/admin/ingest/reprocess/5', route => fulfillJson(route,{id:5,status:state,
    preview:{before:preview,after:preview,pairsRebuilt:1,textChanged:false,note:'Review matches before applying.'}}))
  await page.route('**/api/admin/ingest/reprocess/5/apply', route => {state='APPLIED';return route.fulfill({status:204})})
  await page.route('**/api/admin/ingest/reprocess/5/rollback', route => {state='ROLLED_BACK';return route.fulfill({status:204})})
  await page.route('**/api/admin/ingest/reprocess/diagnostics/*', route => fulfillJson(route,{
    editionId:Number(route.request().url().split('/').pop()),sentences:2,warningCount:1,counts:{punctuation_fragment:1},truncated:false,
    findings:[{segmentId:99,rule:'punctuation_fragment',text:'»',explanation:'Review the preceding sentence.',previousText:'The bird was cold.',nextText:'It waited.'}],
  }))
  await page.goto('/admin/ingest')
  await page.getByText('Reprocess existing pairs',{exact:true}).click()
  await page.getByLabel('Reprocess first edition').selectOption('10')
  await page.getByLabel('Reprocess other edition').selectOption('20')
  await page.getByRole('button',{name:'Inspect extraction (read-only)'}).click()
  await page.getByText('Edition #10: 1 review hint(s) across 2 sentences').click()
  await page.getByText('Surrounding text',{exact:true}).first().click()
  await expect(page.getByText('Before: The bird was cold.').first()).toBeVisible()
  await expect(page.getByLabel('Reprocessing operation')).toHaveValue('alignment')
  await expect(page.getByRole('button',{name:'Prepare replacement'})).toHaveClass(/\bbtn\b/)
  await expect(page.getByRole('button',{name:'Prepare replacement'})).toHaveCSS('display','inline-flex')
  await page.getByRole('button',{name:'Prepare replacement'}).click()
  await expect(page.getByRole('heading',{name:'Reprocessing #5 · READY'})).toBeVisible()
  expect(submitted).toMatchObject({sourceId:10,targetId:20,mode:'alignment',confirmPaid:false,editionIds:[]})
  await expect(page.getByRole('button',{name:'Apply replacement'})).toBeDisabled()
  await expect(page.getByRole('link',{name:'Download full before/after comparison'})).toHaveAttribute('href','/api/admin/ingest/reprocess/5/comparison')
  await page.getByText('Inspect opening matches').last().click()
  await expect(page.getByText('Der Vogel fror. Er hatte Hunger.').last()).toBeVisible()
  await page.setViewportSize({width:390,height:844})
  await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.getByLabel('I reviewed the preview and want to replace the affected content and matches.').check()
  await page.getByRole('button',{name:'Apply replacement'}).click()
  await expect(page.getByRole('heading',{name:'Reprocessing #5 · APPLIED'})).toBeVisible()
  await page.getByLabel(/Restore the exact content and alignments/).check()
  await page.getByRole('button',{name:'Roll back this run'}).click()
  await expect(page.getByRole('heading',{name:'Reprocessing #5 · ROLLED_BACK'})).toBeVisible()
})

test('reprocessing shows a styled disabled button and its worker blocker beside it', async ({page}) => {
  await page.route('**/api/admin/ingest/reprocess/options', route => fulfillJson(route,{enabled:false,editions:[
    {id:10,workId:101,title:'Smoke Book',lang:'en',generated:false,fileAvailable:true},
    {id:20,workId:101,title:'Smoke Book',lang:'el',generated:true,fileAvailable:false},
  ]}))
  await page.route(/\/api\/admin\/ingest\/reprocess$/, route => fulfillJson(route,[]))
  await page.goto('/admin/ingest')
  await page.getByText('Reprocess existing pairs',{exact:true}).click()
  await page.getByLabel('Reprocess first edition').selectOption('10')
  await page.getByLabel('Reprocess other edition').selectOption('20')
  const button=page.getByRole('button',{name:'Prepare replacement'})
  await expect(button).toBeDisabled()
  await expect(button).toHaveCSS('opacity','0.45')
  await expect(button).toHaveCSS('display','inline-flex')
  await expect(page.locator('#reprocess-prepare-hint')).toContainText('alignment worker is not configured')
})

for (const hasSelectedPronunciation of [true, false]) {
  test(`dictionary IPA stays attached to its headword (selected IPA: ${hasSelectedPronunciation})`, async ({page}) => {
    await page.route('**/api/translate/word', route => fulfillJson(route, {
      dictionary: true, translated: 'länger', baseSurface: 'long', partOfSpeech: 'adjective',
      translations: ['länger'], sourceName: 'Wiktionary', entries: [
        {id: 1, surface: 'longer', baseSurface: 'long', partOfSpeech: 'adjective', formTags: ['comparative'],
          definitions: ['comparative form of long'], pronunciations: hasSelectedPronunciation ? [{ipa: '[ˈlɒŋɡə]', tags: ['UK']}] : []},
        {id: 2, surface: 'long', partOfSpeech: 'adjective', translations: ['lang'], pronunciations: [{ipa: '/lɔŋ/', tags: ['US']}]},
      ],
    }))
    await page.goto('/reader?bookId=101&src=en&tgt=de')
    const sentence = page.locator('[data-sentence-id="1"]')
    await expect(sentence).toContainText('longer')
    await sentence.evaluate(node => {
      const walker = document.createTreeWalker(node, NodeFilter.SHOW_TEXT)
      let text = walker.nextNode()
      while (text && !text.textContent?.includes('longer')) text = walker.nextNode()
      if (!text?.textContent) throw new Error('Missing fixture word')
      const start = text.textContent.indexOf('longer')
      const range = document.createRange()
      range.setStart(text, start)
      range.setEnd(text, start + 6)
      getSelection()?.removeAllRanges()
      getSelection()?.addRange(range)
      node.dispatchEvent(new MouseEvent('mouseup', {bubbles: true, clientX: 120, clientY: 120}))
    })
    await page.getByRole('button', {name: 'Translate', exact: true}).click()
    const base = page.getByRole('group', {name: 'Pronunciation of long', exact: true})
    await expect(base).toContainText('/lɔŋ/')
    const selected = page.getByRole('group', {name: 'Pronunciation of longer', exact: true})
    if (hasSelectedPronunciation) {
      await expect(selected).toContainText('[ˈlɒŋɡə]')
      await expect(selected).not.toContainText('/lɔŋ/')
      await expect(selected).toContainText('UK')
      const hideForms = page.getByRole('button', {name: /Hide grammatical forms/})
      if (await hideForms.count()) await hideForms.click()
      await expect(selected).toBeVisible()
    } else {
      await expect(selected).toHaveCount(0)
    }
    await page.setViewportSize({width: 390, height: 844})
    await expect.poll(() => page.locator('.popover-surface').evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true)
    if (hasSelectedPronunciation) await page.screenshot({path: '/tmp/mlr-dictionary-pronunciation.png'})
  })
}

test('profile keeps user and admin actions out of the main navigation', async ({ page }) => {
  await page.goto('/profile')

  const navigation = page.getByRole('navigation')
  await expect(navigation.getByRole('link').allTextContents()).resolves.toEqual(['Catalog', 'Reader', 'Profile'])
  await expect(page.getByRole('heading', { name: 'Admin' })).toBeVisible()
  await expect(page.getByRole('link', { name: 'Vocabulary' })).toBeVisible()
  await expect(page.getByRole('link', { name: 'Admin panel' })).toBeVisible()
  await expect(page.getByRole('link', { name: /^Content Ingestion/ })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Log out' })).toBeVisible()

  await page.setViewportSize({ width: 390, height: 844 })
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true)
})

test('standard user profile only exposes personal actions', async ({ page }) => {
  await page.route('**/api/me', route => fulfillJson(route, {
    authenticated: true,
    user: {
      id: 2,
      email: 'reader@example.test',
      displayName: 'Reader',
      roles: ['USER'],
    },
  }))

  await page.goto('/profile')

  await expect(page.getByRole('heading', { name: 'Reader', exact: true })).toBeVisible()
  await expect(page.getByRole('link', { name: 'Vocabulary' })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Log out' })).toBeVisible()
  await expect(page.getByRole('link', { name: 'Admin panel' })).toHaveCount(0)
  await expect(page.getByRole('link', { name: /^Content Ingestion/ })).toHaveCount(0)
})

test('about explains reader features, ingestion, and architecture', async ({ page }) => {
  await page.goto('/about')

  await expect(page).toHaveTitle('About — Multilang Reader')
  await expect(page.getByRole('heading', { name: 'Read across languages without losing your place.' })).toBeVisible()
  await expect(page.getByRole('heading', { name: 'One text, several ways in' })).toBeVisible()
  await expect(page.getByRole('list', { name: 'Book ingestion pipeline' }).getByRole('listitem')).toHaveCount(7)
  await expect(page.getByRole('heading', { name: 'A modular full-stack pet project' })).toBeVisible()
  await expect(page.getByText('PostgreSQL + pgvector')).toBeVisible()

  await page.setViewportSize({ width: 390, height: 844 })
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true)
})

test('admin ingestion accepts txt upload and shows completed status', async ({ page }) => {
  let uploadBody = ''

  await page.route('**/api/admin/ingest/jobs/upload', async route => {
    uploadBody = route.request().postData() ?? ''
    await fulfillJson(route, { jobId: 77, status: 'PENDING', statusUrl: '/api/admin/ingest/jobs/77' }, 202)
  })
  await page.route('**/api/admin/ingest/jobs/77', route => fulfillJson(route, {
    id: 77,
    status: 'SUCCEEDED',
    step: 'done',
    message: 'Imported',
    error: null,
    workTitle: 'Admin TXT Book',
    lang: 'de',
    fileSpec: 'file:/tmp/admin-txt-book.epub',
    workId: 101,
    editionId: 202,
    chapters: 1,
    paragraphs: 1,
    sentences: 1,
  }))

  await page.goto('/admin/ingest')
  await page.getByLabel('Title').fill('Admin TXT Book')
  await page.getByLabel('Original language').fill('en')
  await page.getByLabel('Language', { exact: true }).fill('de')
  await page.getByLabel('EPUB, TXT, or PDF file').setInputFiles({
    name: 'admin-book.txt',
    mimeType: 'text/plain',
    buffer: Buffer.from('Chapter 1\n\nHello from txt.'),
  })
  await page.getByRole('button', { name: 'Start ingestion' }).click()

  await expect(page.getByText('SUCCEEDED')).toBeVisible()
  expect(uploadBody).toContain('name="workTitle"')
  expect(uploadBody).toContain('Admin TXT Book')
  expect(uploadBody).toContain('name="originalLang"')
  expect(uploadBody).toContain('en')
  expect(uploadBody).toContain('filename="admin-book.txt"')
})

test('admin ingestion queues generated literary edition for an existing source', async ({ page }) => {
  let generationBody = ''

  await page.route('**/api/admin/ingest/jobs/generate-literary', async route => {
    generationBody = route.request().postData() ?? ''
    await fulfillJson(route, { jobId: 78, status: 'PENDING', statusUrl: '/api/admin/ingest/jobs/78' }, 202)
  })
  await page.route('**/api/admin/ingest/jobs/78', route => fulfillJson(route, {
    id: 78,
    status: 'SUCCEEDED',
    step: 'done',
    message: 'Generated',
    error: null,
    workTitle: 'Smoke Book',
    lang: 'fr',
    fileSpec: 'ai-literary://en/fr/Smoke Book',
    workId: 101,
    editionId: 203,
    chapters: 1,
    paragraphs: 1,
    sentences: 2,
  }))

  await page.goto('/admin/ingest')
  await page.getByLabel('Existing work').selectOption('101')
  await page.getByRole('button', { name: 'AI', exact: true }).click()
  await page.getByLabel('Target edition language').fill('fr')
  await page.getByText('Edition credits', { exact: true }).click()
  await page.getByLabel('Publisher').fill('Generated Press')
  await page.getByText('Advanced translation settings').click()
  await page.getByLabel('Model').selectOption('gpt-4o-mini')
  await page.getByLabel('Maximum source characters').fill('25000')
  await page.getByLabel('Characters per AI request').fill('1200')
  await page.getByLabel('Previous-text context').fill('300')
  await page.getByRole('button', { name: 'Start ingestion' }).click()

  await expect(page.getByText('2 sentences')).toBeVisible()
  expect(JSON.parse(generationBody)).toMatchObject({
    workTitle: 'Smoke Book',
    sourceLang: 'en',
    targetLang: 'fr',
    year: 2026,
    publisher: 'Generated Press',
    translator: 'AI literary translation',
    bodyOnly: true,
    replaceExisting: true,
    maxSourceChars: 25000,
    chunkMaxChars: 1200,
    contextChars: 300,
    model: 'gpt-4o-mini',
  })
})

test('admin ingestion submits one source and two AI targets from the real button click', async ({ page }) => {
  const generatedTargets: string[] = []
  let uploadCount = 0
  let nextJobId = 80

  await page.route('**/api/admin/ingest/jobs/upload', route => {
    uploadCount += 1
    return fulfillJson(route, { jobId: 79, status: 'PENDING', statusUrl: '/api/admin/ingest/jobs/79' }, 202)
  })
  await page.route('**/api/admin/ingest/jobs/79', route => fulfillJson(route, {
    id: 79, status: 'SUCCEEDED', workTitle: 'Campos test', lang: 'es', fileSpec: 'file:/tmp/campos.txt',
    workId: 102, editionId: 204, chapters: 2, paragraphs: 2, sentences: 2,
  }))
  await page.route('**/api/admin/ingest/jobs/generate-literary', async route => {
    const body = JSON.parse(route.request().postData() ?? '{}') as {targetLang: string}
    generatedTargets.push(body.targetLang)
    const jobId = nextJobId++
    return fulfillJson(route, { jobId, status: 'PENDING', statusUrl: `/api/admin/ingest/jobs/${jobId}` }, 202)
  })
  await page.route(/\/api\/admin\/ingest\/jobs\/(80|81)$/, route => fulfillJson(route, {
    id: Number(new URL(route.request().url()).pathname.split('/').pop()),
    status: 'SUCCEEDED', workTitle: 'Campos test', lang: 'translated',
    fileSpec: 'ai-literary://es/translated/Campos test', workId: 102, editionId: 205,
    chapters: 2, paragraphs: 2, sentences: 2,
  }))

  await page.goto('/admin/ingest')
  await page.getByLabel('Title').fill('Campos test')
  await page.getByLabel('Original language').fill('es')
  await page.getByLabel('Language', { exact: true }).fill('es')
  await page.getByLabel('EPUB, TXT, or PDF file').setInputFiles({
    name: 'campos.txt', mimeType: 'text/plain', buffer: Buffer.from('I\nPrimera estrofa.'),
  })
  await page.getByRole('button', { name: 'Add another translation' }).click()
  await page.getByRole('button', { name: 'Add another translation' }).click()
  const aiButtons = page.getByRole('button', { name: 'AI' })
  await aiButtons.nth(1).click()
  await aiButtons.nth(2).click()
  const targets = page.getByLabel('Target edition language')
  await targets.nth(0).fill('en')
  await targets.nth(1).fill('ru')

  await page.getByRole('button', { name: 'Start ingestion' }).click()

  await expect.poll(() => uploadCount).toBe(1)
  await expect.poll(() => generatedTargets).toEqual(['en', 'ru'])
})

test('Greek adaptation can be the left edition and reuse a saved original', async ({ page }) => {
  let generation: Record<string, unknown> | null = null
  let uploads = 0
  await page.route('**/api/admin/ingest/jobs/upload', route => { uploads++; return fulfillJson(route, {}, 500) })
  await page.route('**/api/admin/ingest/jobs/generate-literary', route => {
    generation = route.request().postDataJSON()
    return fulfillJson(route, {jobId: 90, status: 'PENDING'}, 202)
  })
  await page.route('**/api/admin/ingest/jobs/90', route => fulfillJson(route, {id: 90, status: 'SUCCEEDED', workTitle: 'Smoke Book', lang: 'el', fileSpec: 'ai-literary://en/el/Smoke Book', workId: 101, editionId: 210, chapters: 1, paragraphs: 1, sentences: 3}))
  await page.goto('/admin/ingest')
  await page.getByLabel('Existing work').selectOption('101')
  await page.getByRole('button', {name: 'Saved edition'}).click()
  await page.getByRole('button', {name: 'Add another translation'}).click()
  await page.getByLabel('Target edition language').fill('el')
  await page.getByLabel('Reading level', {exact: true}).selectOption('A2/B1')
  await page.getByRole('button', {name: 'Swap reading sides'}).click()
  await expect(page.getByRole('article', {name: 'Edition 1', exact: true}).getByLabel('Target edition language')).toHaveValue('el')
  await expect(page.getByLabel('Model', {exact: true})).not.toBeVisible()
  await page.getByText('Advanced translation settings', {exact: true}).click()
  await page.getByLabel('Import dictionary entries for this AI edition').check()
  await page.getByLabel('Dictionary translations into', {exact: false}).fill('en, ru')
  await page.screenshot({path: '/tmp/mlr-ingestion-pair-desktop.png', fullPage: true})
  await page.setViewportSize({width: 390, height: 844})
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true)
  await page.screenshot({path: '/tmp/mlr-ingestion-pair-mobile.png', fullPage: true})
  await page.setViewportSize({width: 320, height: 844})
  await page.getByRole('button', {name: 'Switch to dark mode', exact: true}).click()
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true)
  await page.screenshot({path: '/tmp/mlr-ingestion-pair-dark-mobile.png', fullPage: true})
  await page.getByRole('button', {name: 'Start ingestion'}).click()
  await expect.poll(() => generation).toMatchObject({sourceLang: 'en', targetLang: 'el', cefrLevel: 'A2/B1', dictionaryWarmup: true, dictionaryTargetLangs: ['en', 'ru']})
  expect(uploads).toBe(0)
})

test('catalog and reader can open an AI edition on the left', async ({ page }) => {
  await page.route('**/api/catalog/books', route => fulfillJson(route, [{...catalog[0], langs: ['en', 'el'], editionMeta: {en: {aiGenerated: false}, el: {aiGenerated: true, cefrLevel: 'A2/B1'}}}]))
  await page.route('**/api/reader/pages?**', route => {
    const params = new URL(route.request().url()).searchParams
    return fulfillJson(route, {bookId: '101', src: params.get('src'), tgt: params.get('tgt'), title: 'Smoke Book', page: 0, size: 20, totalSrc: 1, totalTgt: 1, sourceAiGenerated: true, sourceCefrLevel: 'A2/B1', left: [{id: 10, text: 'Το αγόρι μπήκε στον κήπο.'}], right: [{id: 11, text: 'The boy entered the garden.'}], alignments: [{leftId: 10, rightId: 11, score: 1}]})
  })
  await page.goto('/')
  await page.getByLabel('Reading language', {exact: true}).selectOption('el')
  await page.getByRole('link', {name: 'Greek / English AI · A2/B1'}).click()
  await expect(page).toHaveURL(/src=el&tgt=en/)
  await expect(page.getByText('Reading (EL - AI · A2/B1 adaptation)', {exact: true})).toBeVisible()
  await page.getByRole('button', {name: 'Swap sides', exact: true}).click()
  await expect(page).toHaveURL(/src=en&tgt=el/)
})

test('admin dashboard shows metrics and links to ingestion', async ({ page }) => {
  await page.goto('/admin')

  await expect(page.getByRole('heading', { name: 'Metrics dashboard' })).toBeVisible()
  await expect(page.getByText('Translations today')).toBeVisible()
  await expect(page.getByText('Smoke Book')).toBeVisible()
  await page.getByRole('link', { name: 'Open ingestion' }).click()
  await expect(page).toHaveURL(/\/admin\/ingest/)
})
