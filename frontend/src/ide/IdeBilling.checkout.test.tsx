import {act} from 'react';
import {createRoot} from 'react-dom/client';
import {MemoryRouter} from 'react-router-dom';
import {expect, it, vi} from 'vitest';
import {IdePlans} from './IdeBilling';

vi.mock('@/lib/api/billing', () => ({
  fetchPlans: async () => [
    {id: 'annual-id', tier: 'PRO', period: 'ANNUAL', baseAmountUsd: 24000, active: true},
  ],
}));
vi.mock('@/stores/useAuthStore', () => ({
  selectNormalizedTier: () => 'FREE',
  selectIsSuperAdmin: () => false,
  useAuthStore: (select: (state: unknown) => unknown) => select({user: {orgRole: 'ORG_ADMIN'}}),
}));

it('subscribes to the annual-only row shown and rejects a missing checkout URL', async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('localStorage', {getItem: () => null});
  const request = vi.fn(async (_url: string, _options: RequestInit) => ({
    ok: true,
    json: async () => ({}),
  }));
  vi.stubGlobal('fetch', request);
  const host = document.createElement('div');
  const root = createRoot(host);
  try {
    await act(async () =>
      root.render(
        <MemoryRouter>
          <IdePlans />
        </MemoryRouter>,
      ),
    );
    expect(host.textContent).toContain('240');
    expect(host.textContent).toContain('/yr');
    const button = Array.from(host.querySelectorAll('button')).find(
      (b) => b.textContent === 'Upgrade',
    );
    if (!button) throw new Error('Missing annual upgrade action');
    await act(async () => button.click());
    expect(request).toHaveBeenCalledWith(
      '/api/billing/subscribe',
      expect.objectContaining({
        method: 'POST',
        body: JSON.stringify({planId: 'annual-id'}),
      }),
    );
    expect(host.textContent).toContain('Checkout link unavailable');
  } finally {
    await act(async () => root.unmount());
    vi.unstubAllGlobals();
  }
});
