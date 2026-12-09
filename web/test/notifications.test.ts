import { describe, it, expect } from 'vitest';
import { notificationsReducer, initialNotificationsState } from '../src/state/notifications';
import { notificationText } from '../src/lib/notificationText';
import type { AppNotification, NotificationPage } from '../src/lib/types';

// Ids are `<timestamp>_<uuid>`: the timestamp prefix sorts in time order, so string order is time order.
const ID_0001 = '20261201T120000000Z_11111111-1111-4111-8111-111111111111';
const ID_0002 = '20261201T120100000Z_22222222-2222-4222-8222-222222222222';
const ID_0003 = '20261201T120200000Z_33333333-3333-4333-8333-333333333333';
const ID_0004 = '20261201T120300000Z_44444444-4444-4444-8444-444444444444';

const RECIPIENT = '55555555-5555-4555-8555-555555555555';
const ACTOR = '66666666-6666-4666-8666-666666666666';
const APPLICATION = '77777777-7777-4777-8777-777777777777';
const JOB = '88888888-8888-4888-8888-888888888888';

function note(id: string, over: Partial<AppNotification> = {}): AppNotification {
  return {
    id,
    type: 'application.submitted',
    recipient_id: RECIPIENT,
    actor_id: ACTOR,
    actor_name: 'Ana',
    application_id: APPLICATION,
    job_id: JOB,
    created_at: '2026-12-01T12:00:00Z',
    read_at: null,
    emailed_at: null,
    ...over,
  };
}

function page(items: AppNotification[], next_cursor: string | null = null): NotificationPage {
  return { items, next_cursor };
}

describe('notificationsReducer', () => {
  it('loaded sets items newest first and unread from read_at', () => {
    const state = notificationsReducer(initialNotificationsState, {
      type: 'loaded',
      page: page([note(ID_0001), note(ID_0002, { read_at: '2026-12-01T12:05:00Z' })], 'cursor-1'),
      append: false,
    });

    expect(state.order).toEqual([ID_0002, ID_0001]);
    expect(Object.keys(state.byId).sort()).toEqual([ID_0001, ID_0002]);
    expect(state.unread).toBe(1);
    expect(state.nextCursor).toBe('cursor-1');
    expect(state.loaded).toBe(true);
  });

  it('live prepends and increments unread', () => {
    const loaded = notificationsReducer(initialNotificationsState, {
      type: 'loaded',
      page: page([note(ID_0001, { read_at: '2026-12-01T12:05:00Z' })]),
      append: false,
    });
    expect(loaded.unread).toBe(0);

    const state = notificationsReducer(loaded, {
      type: 'live',
      notification: note(ID_0002),
    });

    expect(state.order).toEqual([ID_0002, ID_0001]);
    expect(state.unread).toBe(1);
    expect(state.byId[ID_0002]?.id).toBe(ID_0002);
  });

  it('a duplicate id changes nothing, even when the copy carries a different read_at', () => {
    const loaded = notificationsReducer(initialNotificationsState, {
      type: 'loaded',
      page: page([note(ID_0002)]),
      append: false,
    });
    expect(loaded.unread).toBe(1);

    const state = notificationsReducer(loaded, {
      type: 'live',
      notification: note(ID_0002, { read_at: '2026-12-01T12:09:00Z' }),
    });

    expect(state).toEqual(loaded);
    expect(state.order).toEqual([ID_0002]);
    expect(state.byId[ID_0002]?.read_at).toBeNull();
    expect(state.unread).toBe(1);

    // The same duplicate arriving in a loaded page: the first copy and the unread count are kept.
    const fromPage = notificationsReducer(loaded, {
      type: 'loaded',
      page: page([note(ID_0002, { read_at: '2026-12-01T12:09:00Z' })]),
      append: false,
    });
    expect(fromPage.order).toEqual([ID_0002]);
    expect(fromPage.byId[ID_0002]?.read_at).toBeNull();
    expect(fromPage.unread).toBe(1);
  });

  it('a first page that arrives after live items keeps them, ordered by id', () => {
    const live3 = notificationsReducer(initialNotificationsState, {
      type: 'live',
      notification: note(ID_0003),
    });
    const live1 = notificationsReducer(live3, {
      type: 'live',
      notification: note(ID_0001),
    });
    expect(live1.order).toEqual([ID_0003, ID_0001]);

    const state = notificationsReducer(live1, {
      type: 'loaded',
      page: page([note(ID_0002), note(ID_0004)], 'cursor-page'),
      append: false,
    });

    expect(state.order).toEqual([ID_0004, ID_0003, ID_0002, ID_0001]);
    expect(Object.keys(state.byId).sort()).toEqual([ID_0001, ID_0002, ID_0003, ID_0004]);
    expect(state.unread).toBe(4);
    expect(state.nextCursor).toBe('cursor-page');
    expect(state.loaded).toBe(true);
  });

  it('a live item or a second non-append page never changes nextCursor', () => {
    const loaded = notificationsReducer(initialNotificationsState, {
      type: 'loaded',
      page: page([note(ID_0002)], 'cursor-page'),
      append: false,
    });
    expect(loaded.nextCursor).toBe('cursor-page');

    const afterLive = notificationsReducer(loaded, {
      type: 'live',
      notification: note(ID_0003),
    });
    expect(afterLive.nextCursor).toBe('cursor-page');
    expect(afterLive.order).toEqual([ID_0003, ID_0002]);

    const afterSecondPage = notificationsReducer(afterLive, {
      type: 'loaded',
      page: page([note(ID_0001)], 'cursor-other'),
      append: false,
    });
    expect(afterSecondPage.nextCursor).toBe('cursor-page');
    expect(afterSecondPage.order).toEqual([ID_0003, ID_0002, ID_0001]);

    const appended = notificationsReducer(afterSecondPage, {
      type: 'loaded',
      page: page([note(ID_0004)], 'cursor-next'),
      append: true,
    });
    expect(appended.nextCursor).toBe('cursor-next');
  });

  it('loaded with append adds the older page and keeps nextCursor of the last page', () => {
    const first = notificationsReducer(initialNotificationsState, {
      type: 'loaded',
      page: page([note(ID_0002)], 'cursor-1'),
      append: false,
    });

    const state = notificationsReducer(first, {
      type: 'loaded',
      page: page([note(ID_0001)], 'cursor-2'),
      append: true,
    });

    expect(state.order).toEqual([ID_0002, ID_0001]);
    expect(state.unread).toBe(2);
    expect(state.nextCursor).toBe('cursor-2');
  });

  it('read sets read_at and decrements unread once (a second read does nothing)', () => {
    const loaded = notificationsReducer(initialNotificationsState, {
      type: 'loaded',
      page: page([note(ID_0002)]),
      append: false,
    });
    expect(loaded.unread).toBe(1);

    const firstReadAt = '2026-12-01T12:10:00Z';
    const once = notificationsReducer(loaded, {
      type: 'read',
      notification: note(ID_0002, { read_at: firstReadAt }),
    });

    expect(once.byId[ID_0002]?.read_at).toBe(firstReadAt);
    expect(once.unread).toBe(0);

    const secondReadAt = '2026-12-01T12:20:00Z';
    const twice = notificationsReducer(once, {
      type: 'read',
      notification: note(ID_0002, { read_at: secondReadAt }),
    });

    expect(twice).toEqual(once);
    expect(twice.byId[ID_0002]?.read_at).toBe(firstReadAt);
    expect(twice.unread).toBe(0);
  });

  it('a live item older than the newest one is placed by id order, not at the top', () => {
    const loaded = notificationsReducer(initialNotificationsState, {
      type: 'loaded',
      page: page([note(ID_0003)]),
      append: false,
    });

    const state = notificationsReducer(loaded, {
      type: 'live',
      notification: note(ID_0001),
    });

    expect(state.order).toEqual([ID_0003, ID_0001]);
    expect(state.order[0]).toBe(ID_0003);
    expect(state.unread).toBe(2);
  });
});

// W3: notificationText: a withdrawal reads as Application withdrawn by <who>
describe('notificationText', () => {
  it('W3: a withdrawal reads as Application withdrawn by <who>', () => {
    expect(notificationText({ type: 'application.withdrawn', actor_name: 'Ana' } as AppNotification)).toBe('Application withdrawn by Ana');
    expect(notificationText({ type: 'application.withdrawn', actor_name: null } as AppNotification)).toBe('Application withdrawn by Someone');
    expect(notificationText({ type: 'application.withdrawn', actor_name: '' } as AppNotification)).toBe('Application withdrawn by Someone');
  });
});
