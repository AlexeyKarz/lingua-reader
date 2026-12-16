export type ReaderAlignmentLink = { leftId: number; rightId: number; score: number; groupId?: string | null }

/** A multi-sentence match is a corresponding passage, not a single best sentence. */
export function oppositeSentenceIds(links: ReaderAlignmentLink[], id: number, side: 'left' | 'right'): Set<number> {
    return new Set(links.filter(link => (side === 'left' ? link.leftId : link.rightId) === id)
        .map(link => side === 'left' ? link.rightId : link.leftId))
}

export function highlightedPassageIds(links: ReaderAlignmentLink[], rightId: number | null): Set<number> {
    if (rightId === null) return new Set()
    const groups = new Set(links.filter(link => link.rightId === rightId && link.groupId).map(link => link.groupId))
    return new Set([rightId, ...links.filter(link => link.groupId && groups.has(link.groupId)).map(link => link.rightId)])
}
