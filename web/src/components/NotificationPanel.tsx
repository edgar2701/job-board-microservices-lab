import { notificationText } from '../lib/notificationText';
import type { NotificationsState } from '../state/notifications';

export interface NotificationPanelProps {
  state: NotificationsState;
  onMarkRead(id: string): void;
  onLoadMore(): void;
  onOpenApplication(applicationId: string): void;
}

export function NotificationPanel(props: NotificationPanelProps) {
  const { state, onMarkRead, onLoadMore, onOpenApplication } = props;

  return (
    <section className="notification-panel">
      <div className="section-header">
        <h2>Notifications</h2>
        <p className="unread-count">{`${state.unread} unread`}</p>
      </div>
      {state.order.length === 0 && <p className="empty-state">No notifications</p>}
      <ul className="notification-list">
        {state.order.map((id) => {
          const item = state.byId[id];
          if (item === undefined) return null;
          const unread = item.read_at === null;
          return (
            <li key={item.id} className={unread ? 'notification notification-unread' : 'notification'}>
              <p>{notificationText(item)}</p>
              <div className="notification-actions">
                {unread && (
                  <button type="button" className="btn-secondary" onClick={() => onMarkRead(item.id)}>
                    Mark as read
                  </button>
                )}
                {item.type === 'application.submitted' && (
                  <button type="button" onClick={() => onOpenApplication(item.application_id)}>
                    View application
                  </button>
                )}
              </div>
            </li>
          );
        })}
      </ul>
      {state.nextCursor !== null && (
        <button type="button" className="btn-secondary" onClick={() => onLoadMore()}>
          Load more
        </button>
      )}
    </section>
  );
}
