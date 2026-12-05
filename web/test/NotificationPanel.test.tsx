// @vitest-environment jsdom
import { it, expect, vi, afterEach } from 'vitest';
import { render, screen, cleanup } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { NotificationPanel } from '../src/components/NotificationPanel';
import type { NotificationsState } from '../src/state/notifications';
import type { AppNotification } from '../src/lib/types';

afterEach(cleanup);

const APP_ID = '0b6f9c1e-1111-4222-8333-444455556666';
const JOB_ID = '00000000-0000-4000-8000-000000000001';

function notification(id: string, over: Partial<AppNotification> = {}): AppNotification {
  return {
    id,
    type: 'application.submitted',
    recipient_id: 'u-recruiter',
    actor_id: 'u-candidate',
    actor_name: 'Ana',
    application_id: APP_ID,
    job_id: JOB_ID,
    created_at: '2026-12-02T10:00:00Z',
    read_at: null,
    emailed_at: null,
    ...over,
  };
}

function panelState(items: AppNotification[], unread: number): NotificationsState {
  return {
    byId: Object.fromEntries(items.map((item) => [item.id, item])),
    order: items.map((item) => item.id),
    unread,
    nextCursor: null,
    loaded: true,
  };
}

it('NotificationPanel renders an actor_name of "<script>alert(1)</script>" as text', () => {
  const ACTOR = '<script>alert(1)</script>';
  const item = notification('20261202T100000000Z_0b6f9c1e-1111-4222-8333-444455556661', { actor_name: ACTOR });
  const { container } = render(
    <NotificationPanel
      state={panelState([item], 1)}
      onMarkRead={vi.fn()}
      onLoadMore={vi.fn()}
      onOpenApplication={vi.fn()}
    />,
  );

  expect(container.querySelector('script')).toBeNull();
  expect(container.textContent).toContain(`New application from ${ACTOR}`);
});

it('NotificationPanel shows the unread count and marks one read on click', async () => {
  const unread = notification('20261202T100000000Z_0b6f9c1e-1111-4222-8333-444455556661', { actor_name: 'Ana' });
  const alreadyRead = notification('20261201T090000000Z_0b6f9c1e-1111-4222-8333-444455556662', {
    actor_name: 'Luis',
    type: 'application.accepted',
    read_at: '2026-12-01T11:00:00Z',
  });
  const onMarkRead = vi.fn();
  render(
    <NotificationPanel
      state={panelState([unread, alreadyRead], 1)}
      onMarkRead={onMarkRead}
      onLoadMore={vi.fn()}
      onOpenApplication={vi.fn()}
    />,
  );
  const user = userEvent.setup();

  expect(screen.getByText('1 unread')).toBeTruthy();
  await user.click(screen.getByRole('button', { name: 'Mark as read' }));

  expect(onMarkRead).toHaveBeenCalledTimes(1);
  expect(onMarkRead).toHaveBeenCalledWith(unread.id);
});
