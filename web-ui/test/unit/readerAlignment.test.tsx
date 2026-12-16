import {describe, expect, it} from 'vitest'
import {highlightedPassageIds, oppositeSentenceIds} from '../../src/readerAlignment'

describe('semantic passage links', () => {
    const links = [
        {leftId: 1, rightId: 11, score: .9, groupId: 'a'},
        {leftId: 1, rightId: 12, score: .9, groupId: 'a'},
        {leftId: 1, rightId: 13, score: .9, groupId: 'a'},
        {leftId: 2, rightId: 14, score: .8},
    ]
    it('includes all sentences of a 1:3 match in either reading direction', () => {
        expect([...oppositeSentenceIds(links, 1, 'left')]).toEqual([11, 12, 13])
        expect([...oppositeSentenceIds(links, 12, 'right')]).toEqual([1])
    })
    it('highlights only the explicit semantic group', () => {
        expect([...highlightedPassageIds(links, 11)].sort((a,b) => a-b)).toEqual([11,12,13])
        expect([...highlightedPassageIds(links, 14)]).toEqual([14])
        expect([...highlightedPassageIds(links, null)]).toEqual([])
    })
})
