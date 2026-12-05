import type { StreamStatus } from '../lib/stream';

export interface ConnectionBadgeProps {
  status: StreamStatus;
}

// The label is the text, so the state is never shown by colour alone.
const LABELS: Record<StreamStatus, string> = {
  connecting: 'Connecting',
  live: 'Live',
  reconnecting: 'Reconnecting',
  offline: 'Offline',
  'too-many-streams': 'Too many tabs open',
};

export function ConnectionBadge(props: ConnectionBadgeProps) {
  const { status } = props;
  return (
    <p role="status" className={`connection-badge connection-badge-${status}`}>
      <span className="connection-dot" aria-hidden="true" />
      {LABELS[status]}
    </p>
  );
}
