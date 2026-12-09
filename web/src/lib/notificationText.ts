import type { AppNotification } from './types';

// The one wording of a notification, shared by the panel and the live toasts.
// The actor name is returned as plain text; React escapes it where it is shown.
export function notificationText(notification: AppNotification): string {
  const who = notification.actor_name || 'Someone';
  switch (notification.type) {
    case 'application.submitted':
      return `New application from ${who}`;
    case 'application.accepted':
      return `Application accepted by ${who}`;
    case 'application.rejected':
      return `Application rejected by ${who}`;
    case 'application.withdrawn':
      return `Application withdrawn by ${who}`;
  }
}
