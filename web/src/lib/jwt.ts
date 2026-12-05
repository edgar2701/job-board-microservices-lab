import type { Role } from './types';

export interface Claims {
  sub: string;
  role: Role;
  exp: number;
}

// Decodes the payload of a JWT. The app never verifies the signature (the services do);
// it only reads the role and the expiry. Returns null for anything that is not a usable token.
export function decodeClaims(token: string): Claims | null {
  // Checked at run time too: a caller may pass a value that is not a string (e.g. a missing field).
  if (typeof token !== 'string') return null;
  const parts = token.split('.');
  if (parts.length !== 3) return null;
  const [, payloadPart] = parts;
  if (payloadPart === undefined || payloadPart === '') return null;

  try {
    const base64 = payloadPart.replace(/-/g, '+').replace(/_/g, '/');
    const padded = base64 + '='.repeat((4 - (base64.length % 4)) % 4);
    const binary = atob(padded);
    const bytes = Uint8Array.from(binary, (char) => char.charCodeAt(0));
    const text = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
    const payload: unknown = JSON.parse(text);
    if (typeof payload !== 'object' || payload === null) return null;

    const { sub, role, exp } = payload as Record<string, unknown>;
    if (typeof sub !== 'string') return null;
    if (role !== 'candidate' && role !== 'recruiter') return null;
    if (typeof exp !== 'number' || !Number.isFinite(exp)) return null;
    return { sub, role, exp };
  } catch {
    return null;
  }
}

// exp is in seconds (JWT), nowMs in milliseconds. A token counts as expired `skewSeconds`
// before its real expiry, so a request is not sent with a token that dies on arrival.
export function isExpired(claims: { exp: number }, nowMs: number, skewSeconds = 30): boolean {
  return nowMs >= (claims.exp - skewSeconds) * 1000;
}
