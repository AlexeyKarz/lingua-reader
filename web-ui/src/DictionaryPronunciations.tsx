export type DictionaryPronunciation = {
    ipa: string
    tags?: string[]
    form?: string
}

export default function DictionaryPronunciations({surface, values}: {
    surface: string
    values?: DictionaryPronunciation[]
}) {
    const unique = [...new Map((values ?? []).filter(value => value?.ipa?.trim()).map(value => [
        JSON.stringify([value.ipa.trim(), value.tags ?? [], value.form ?? '']), value,
    ])).values()]
    if (!unique.length) return null
    return (
        <div className="dictionary-pronunciations mt-2 space-y-2" role="group" aria-label={`Pronunciation of ${surface}`}>
            <div className="dictionary-section-title">Pronunciation · {surface}</div>
            {unique.map((value, index) => {
                const ipa = value.ipa.trim()
                const transcription = ipa.startsWith('/') || ipa.startsWith('[') ? ipa : `/${ipa}/`
                return (
                    <div key={index} className="flex flex-wrap items-baseline gap-x-2 gap-y-1">
                        <span className="muted-copy text-xs" title="International Phonetic Alphabet">IPA</span>
                        <span className="dictionary-ipa theme-heading">{transcription}</span>
                        {value.form && <span className="muted-copy text-sm">form: {value.form}</span>}
                        {!!value.tags?.length && <span className="muted-copy text-sm">{value.tags.join(' · ')}</span>}
                    </div>
                )
            })}
        </div>
    )
}
