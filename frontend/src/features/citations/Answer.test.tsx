import { renderToStaticMarkup } from 'react-dom/server'
import { expect, test } from 'vitest'
import Answer from './Answer'

const sources = [1, 2].map((index) => ({
  index,
  docId: String(index),
  docName: 'doc',
  chunkId: 'chunk',
  snippet: 'excerpt',
}))

test('array indices, code and list headings remain text next to real citations', () => {
  const html = renderToStaticMarkup(
    <Answer text={'【1】 例子 arr[1][2] `[1]` [2024]，见[来源2]'} sources={sources} />,
  )
  expect(html).toContain('arr[1][2]')
  expect(html).toContain('【1】')
  expect(html).toContain('<code>[1]</code>')
  expect(html.match(/class="cite"/g)).toHaveLength(1)
  expect(html).toContain('引用 2 doc')
})

test('adjacent legacy source numbers remain clickable', () => {
  const html = renderToStaticMarkup(<Answer text="依据 [1][2]" sources={sources} />)
  expect(html.match(/class="cite"/g)).toHaveLength(2)
})
