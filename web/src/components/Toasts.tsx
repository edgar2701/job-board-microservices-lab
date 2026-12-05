import type { Toast } from '../state/useLiveNotifications';

export interface ToastsProps {
  toasts: Toast[];
  onDismiss(id: string): void;
}

// The live region stays in the page even when empty, so a toast added later is announced.
export function Toasts(props: ToastsProps) {
  const { toasts, onDismiss } = props;
  return (
    <div className="toasts" aria-live="polite">
      {toasts.map((toast) => (
        <div key={toast.id} className="toast">
          <p>{toast.text}</p>
          <button type="button" onClick={() => onDismiss(toast.id)}>
            Dismiss notification
          </button>
        </div>
      ))}
    </div>
  );
}
