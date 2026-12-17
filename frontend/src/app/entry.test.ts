import { expect, it } from 'vitest'
import { entryPath } from './entry'

it('opens the console for admins even when sign-in began on a conversation', () => {
  for (const path of [undefined, '/', '/chat', '/chat/42?x=1', '/account', '/other']) {
    expect(entryPath('admin', path)).toBe('/admin')
  }
})
it('preserves management deep links only for administrators', () => {
  for (const path of [
    '/admin',
    '/admin/account',
    '/admin/traces?taskId=42',
    '/knowledge/5/documents/6',
  ]) {
    expect(entryPath('admin', path)).toBe(path)
    expect(entryPath('user', path)).toBe('/chat')
  }
})
it('restores personal links for readers and ignores unrelated redirects', () => {
  for (const path of ['/chat/42', '/account']) expect(entryPath('user', path)).toBe(path)
  for (const path of ['//example.com', '/administrator', '/knowledgeable', {}, null]) {
    expect(entryPath('admin', path)).toBe('/admin')
    expect(entryPath('user', path)).toBe('/chat')
  }
})
