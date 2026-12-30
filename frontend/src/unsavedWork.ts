const memoryDrafts = new Map<string, string>();
const STORAGE_PREFIX = 'codeaddict:draft:';

function storageKey(key: string): string {
  return STORAGE_PREFIX + key;
}

export function saveDraft(key: string, value: string): void {
  memoryDrafts.set(key, value);
  try {
    window.sessionStorage.setItem(storageKey(key), value);
  } catch {
    return;
  }
}

export function getDraft(key: string): string | undefined {
  if (memoryDrafts.has(key)) {
    return memoryDrafts.get(key);
  }
  try {
    const stored = window.sessionStorage.getItem(storageKey(key));
    if (stored !== null) {
      memoryDrafts.set(key, stored);
    }
    return stored ?? undefined;
  } catch {
    return undefined;
  }
}

export function clearDraft(key: string): void {
  memoryDrafts.delete(key);
  try {
    window.sessionStorage.removeItem(storageKey(key));
  } catch {
    return;
  }
}
