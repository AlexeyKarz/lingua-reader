import { describe, expect, it } from 'vitest'
import { readerWords } from '../../src/readerWords'

describe('readerWords', () => {
    it('preserves prose exactly, including whitespace and punctuation', () => {
        const text = '«Τι παράξενο!»\n σκέφτηκε. — 1937'
        const parts = readerWords(text)
        expect(parts.map(part => part.text).join('')).toBe(text)
        expect(parts.filter(part => part.word).map(part => part.text)).toEqual(['Τι', 'παράξενο', 'σκέφτηκε'])
        for (const part of parts) expect(text.slice(part.offset, part.offset + part.text.length)).toBe(part.text)
    })
    it('keeps accents, contractions and hyphenated words intact', () => {
        expect(readerWords("l’homme don't mother-in-law a\u0301rbol").filter(part => part.word).map(part => part.text))
            .toEqual(['l’homme', "don't", 'mother-in-law', 'a\u0301rbol'])
    })
    it('handles empty and punctuation-only passages', () => {
        expect(readerWords('')).toEqual([])
        expect(readerWords('… — !').every(part => !part.word)).toBe(true)
    })
})
