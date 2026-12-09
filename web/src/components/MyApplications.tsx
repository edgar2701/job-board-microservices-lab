import { useEffect, useRef, useState } from 'react';
import type { Application } from '../lib/types';
import { useSession } from '../state/session';

export interface MyApplicationsProps {
  items: Application[] | null;
  loaded: boolean;
  failed: boolean;
  error: string | null;
  actionError: string | null;
  withdrawingId: string | null;
  stale: boolean;
  onWithdraw(id: string): void;
}

// Only candidates render this list (App gates it), so it needs no role check of its own.
export function MyApplications(props: MyApplicationsProps) {
  const { items, loaded, failed, error, actionError, withdrawingId, stale, onWithdraw } = props;
  const { api } = useSession();

  // Job titles by job id; a row shows `Job <job_id>` until its title is known.
  const [titles, setTitles] = useState<Record<string, string>>({});
  // Job ids already asked for (answered or not): a title is never fetched twice.
  const askedTitles = useRef(new Set<string>());

  useEffect(() => {
    for (const item of items ?? []) {
      if (askedTitles.current.has(item.job_id)) continue;
      askedTitles.current.add(item.job_id);
      const jobId = item.job_id;
      Promise.resolve()
        .then(() => api.getJob(jobId))
        .then(
          (job) => {
            setTitles((prev) => ({ ...prev, [jobId]: job.title }));
          },
          () => {
            // A failed title shows no error: the row keeps `Job <job_id>`.
          },
        );
    }
  }, [api, items]);

  if (failed) {
    return (
      <p role="alert" className="form-error">
        {error ?? 'The request could not be completed'}
      </p>
    );
  }

  if (!loaded) {
    return <p>Checking…</p>;
  }

  const display = (items ?? []).slice(0, 50);

  return (
    <section className="my-applications">
      <h2>My applications</h2>
      {stale && <p role="status">No sincronizada</p>}
      {actionError !== null && (
        <p role="alert" className="form-error">
          {actionError}
        </p>
      )}
      {display.length === 0 && error === null && <p className="empty-state">You have no applications yet</p>}
      <ul className="application-list">
        {display.map((item) => (
          <li key={item.id} className="application-row">
            <div className="application-info">
              <span>{titles[item.job_id] ?? `Job ${item.job_id}`}</span>
              <span className={`status-pill status-pill-${item.status}`}>Status: {item.status}</span>
            </div>
            {item.status === 'submitted' && (
              <button
                type="button"
                className="btn-secondary"
                onClick={() => onWithdraw(item.id)}
                disabled={withdrawingId !== null}
              >
                {withdrawingId === item.id ? 'Withdrawing…' : 'Withdraw'}
              </button>
            )}
          </li>
        ))}
      </ul>
    </section>
  );
}
