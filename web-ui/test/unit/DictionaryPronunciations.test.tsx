import {render, screen} from '@testing-library/react'
import {describe, expect, it} from 'vitest'
import DictionaryPronunciations from '../../src/DictionaryPronunciations'

describe('dictionary pronunciations', () => {
    it('does not imply a pronunciation exists when the dictionary has none', () => {
        const {container} = render(<DictionaryPronunciations surface="word" values={[]} />)
        expect(container.textContent).toBe('')
    })

    it('preserves phonetic brackets, labels and form qualifiers and removes duplicates', () => {
        render(<DictionaryPronunciations surface="word" values={[
            {ipa: '[wɜːd]', tags: ['UK']}, {ipa: '[wɜːd]', tags: ['UK']},
            {ipa: 'wɝdz', tags: ['US'], form: 'plural'},
        ]} />)
        expect(screen.getAllByText('[wɜːd]')).toHaveLength(1)
        expect(screen.getByText('/wɝdz/')).toBeTruthy()
        expect(screen.getByText('form: plural')).toBeTruthy()
        expect(screen.getByRole('group', {name: 'Pronunciation of word'})).toBeTruthy()
    })
})
