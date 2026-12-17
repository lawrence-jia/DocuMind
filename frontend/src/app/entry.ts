// Only restore links owned by the workspace selected by /user/me.
export function isAdminPath(path: unknown): path is string {
  return typeof path === 'string' && /^\/(admin|knowledge)(?:[/?#]|$)/.test(path)
}

export function entryPath(role: string, requested?: unknown) {
  if (role === 'admin') return isAdminPath(requested) ? requested : '/admin'
  return typeof requested === 'string' && /^\/(chat|account)(?:[/?#]|$)/.test(requested)
    ? requested
    : '/chat'
}
