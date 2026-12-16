/** Keep all spacing/punctuation intact; accents, contractions and compounds belong to their word. */
export function readerWords(text: string): { text: string; word: boolean; offset: number }[] {
    const parts: { text: string; word: boolean; offset: number }[] = []
    const pattern = /[\p{L}\p{M}\p{N}]+(?:['’ʼ-][\p{L}\p{M}\p{N}]+)*/gu
    let offset = 0
    for (const match of text.matchAll(pattern)) {
        if (match.index > offset) parts.push({ text: text.slice(offset, match.index), word: false, offset })
        parts.push({ text: match[0], word: /\p{L}/u.test(match[0]), offset: match.index })
        offset = match.index + match[0].length
    }
    if (offset < text.length) parts.push({ text: text.slice(offset), word: false, offset })
    return parts
}
