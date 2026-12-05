import type { AppNotification, NotificationPage } from '../lib/types';

// The inbox as the screen shows it: items by id, the order (newest first) and the unread count.
export interface NotificationsState {
  byId: Record<string, AppNotification>;
  order: string[];
  unread: number;
  nextCursor: string | null;
  loaded: boolean;
}

export type NotificationsAction =
  | { type: 'loaded'; page: NotificationPage; append: boolean }
  | { type: 'live'; notification: AppNotification }
  | { type: 'read'; notification: AppNotification };

export const initialNotificationsState: NotificationsState = {
  byId: {},
  order: [],
  unread: 0,
  nextCursor: null,
  loaded: false,
};

// Ids are `<timestamp>_<uuid>`, so a descending string compare is newest first.
function orderOf(byId: Record<string, AppNotification>): string[] {
  return Object.keys(byId).sort((a, b) => (a < b ? 1 : a > b ? -1 : 0));
}

function unreadOf(byId: Record<string, AppNotification>): number {
  let count = 0;
  for (const id of Object.keys(byId)) {
    if (byId[id]?.read_at === null) count += 1;
  }
  return count;
}

export function notificationsReducer(
  state: NotificationsState,
  action: NotificationsAction,
): NotificationsState {
  switch (action.type) {
    case 'loaded': {
      // Union by id: an item already known keeps its first copy, nothing is replaced.
      const byId: Record<string, AppNotification> = { ...state.byId };
      for (const item of action.page.items) {
        if (!Object.hasOwn(byId, item.id)) {
          byId[item.id] = item;
        }
      }
      // The cursor of the last page wins for "Load more"; a non-append page after the first one keeps it.
      const nextCursor = action.append || !state.loaded ? action.page.next_cursor : state.nextCursor;
      return {
        byId,
        order: orderOf(byId),
        unread: unreadOf(byId),
        nextCursor,
        loaded: true,
      };
    }

    case 'live': {
      const { notification } = action;
      // A duplicate id changes nothing, even when the copy carries another read_at.
      if (Object.hasOwn(state.byId, notification.id)) return state;
      const byId: Record<string, AppNotification> = { ...state.byId, [notification.id]: notification };
      return {
        byId,
        order: orderOf(byId),
        unread: state.unread + (notification.read_at === null ? 1 : 0),
        nextCursor: state.nextCursor,
        loaded: state.loaded,
      };
    }

    case 'read': {
      const { notification } = action;
      const existing = Object.hasOwn(state.byId, notification.id) ? state.byId[notification.id] : undefined;
      // Unknown id, a second read, or a read that carries no read_at: nothing changes.
      if (existing === undefined || existing.read_at !== null || notification.read_at === null) {
        return state;
      }
      const byId: Record<string, AppNotification> = {
        ...state.byId,
        [notification.id]: { ...existing, read_at: notification.read_at },
      };
      return {
        ...state,
        byId,
        unread: state.unread - 1,
      };
    }
  }
}
