import { describe, it, expect } from 'vitest';
import { decodeClaims, isExpired } from '../src/lib/jwt';

// Builds a token-shaped string: base64url(header).base64url(payload).dummy-signature.
// The app never verifies the signature (the services do), so a dummy one is enough.
function base64url(text: string): string {
  return btoa(text).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function tokenWithPayload(payload: unknown): string {
  const header = base64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  return `${header}.${base64url(JSON.stringify(payload))}.c2lnbmF0dXJl`;
}

describe('jwt', () => {
  it('decodeClaims returns sub, role and exp of a valid token', () => {
    const token = tokenWithPayload({ sub: 'user-1', role: 'candidate', exp: 1_900_000_000 });

    expect(decodeClaims(token)).toEqual({ sub: 'user-1', role: 'candidate', exp: 1_900_000_000 });
  });

  it('decodeClaims returns null for "", "a.b", "a.b.c", a payload that is not JSON and a role other than candidate or recruiter', () => {
    expect(decodeClaims('')).toBeNull();
    expect(decodeClaims('a.b')).toBeNull();
    expect(decodeClaims('a.b.c')).toBeNull();

    const notJson = `${base64url('{"alg":"HS256"}')}.${base64url('not json at all')}.c2ln`;
    expect(decodeClaims(notJson)).toBeNull();

    const otherRole = tokenWithPayload({ sub: 'user-2', role: 'admin', exp: 1_900_000_000 });
    expect(decodeClaims(otherRole)).toBeNull();
  });

  it('decodeClaims returns null for a value that is not a string', () => {
    expect(decodeClaims(undefined as unknown as string)).toBeNull();
    expect(decodeClaims(null as unknown as string)).toBeNull();
    expect(decodeClaims(42 as unknown as string)).toBeNull();
  });

  it('isExpired is false 31 s before exp and true past exp minus the skew', () => {
    const exp = 1_900_000_000; // seconds, as in the JWT

    // 31 s before exp: not expired with the default 30 s skew.
    expect(isExpired({ exp }, (exp - 31) * 1000)).toBe(false);

    // 1 s past exp minus the 30 s skew: expired.
    expect(isExpired({ exp }, (exp - 29) * 1000)).toBe(true);

    // Well past exp: expired.
    expect(isExpired({ exp }, (exp + 60) * 1000)).toBe(true);
  });
});
