import { useEffect, useRef, useState } from 'react';
import { ApiError } from '../lib/api';
import type { Application } from '../lib/types';
import { useSession } from '../state/session';

const LIMIT = 50;

// The Problem detail when there is one, else the title; status 0 means no answer from the server.
function errorText(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status === 0) return 'No connection to the server';
    return error.detail !== '' ? error.detail : error.title;
  }
  return 'The request could not be completed';
}

export function MyApplications() {
  const { api, claims } = useSession();
  const isCandidate = claims?.role === 'candidate';
  const [items, setItems] = useState<Application[]>([]);
  const [loaded, setLoaded] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [withdrawingId, setWithdrawingId] = useState<string | null>(null);
  // Job titles by job id; a row shows `Job <job_id>` until its title is known.
  const [titles, setTitles] = useState<Record<string, string>>({});
  // Job ids already asked for (answered or not): a title is never fetched twice.
  const askedTitles = useRef(new Set<string>());
  // False after unmount: a late title answer changes nothing.
  const mounted = useRef(false);
  // Late answers after unmount (or after a new load) are ignored; a ref guards double clicks.
  const generation = useRef(0);
  const withdrawing = useRef(false);

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  useEffect(() => {
    if (!isCandidate) return;
    for (const item of items) {
      if (askedTitles.current.has(item.job_id)) continue;
      askedTitles.current.add(item.job_id);
      const jobId = item.job_id;
      Promise.resolve()
        .then(() => api.getJob(jobId))
        .then(
          (job) => {
            if (!mounted.current) return;
            setTitles((prev) => ({ ...prev, [jobId]: job.title }));
          },
          () => {
            // A failed title shows no error: the row keeps `Job <job_id>`.
          },
        );
    }
  }, [api, isCandidate, items]);

  useEffect(() => {
    if (!isCandidate) return undefined;
    const mine = ++generation.current;
    Promise.resolve()
      .then(() => api.listMyApplications(LIMIT))
      .then(
        (list) => {
          if (mine !== generation.current) return;
          setItems(list);
          setLoaded(true);
        },
        (caught: unknown) => {
          if (mine !== generation.current) return;
          setError(errorText(caught));
          setLoaded(true);
        },
      );
    return () => {
      generation.current += 1;
      withdrawing.current = false;
    };
  }, [api, isCandidate]);

  function withdraw(id: string): void {
    if (withdrawing.current) return;
    withdrawing.current = true;
    const mine = generation.current;
    setWithdrawingId(id);
    setError(null);
    Promise.resolve()
      .then(() => api.withdraw(id))
      .then(
        (updated) => {
          if (mine !== generation.current) return;
          withdrawing.current = false;
          setWithdrawingId(null);
          setItems((prev) => prev.map((item) => (item.id === updated.id ? updated : item)));
        },
        (caught: unknown) => {
          if (mine !== generation.current) return;
          withdrawing.current = false;
          setWithdrawingId(null);
          setError(errorText(caught));
        },
      );
  }

  // Only candidates have applications; other roles see nothing here.
  if (!isCandidate) return null;

  return (
    <section className="my-applications">
      <h2>My applications</h2>
      {error !== null && (
        <p role="alert" className="form-error">
          {error}
        </p>
      )}
      {loaded && items.length === 0 && error === null && (
        <p className="empty-state">You have no applications yet</p>
      )}
      <ul className="application-list">
        {items.map((item) => (
          <li key={item.id} className="application-row">
            <div className="application-info">
              <span>{titles[item.job_id] ?? `Job ${item.job_id}`}</span>
              <span className={`status-pill status-pill-${item.status}`}>Status: {item.status}</span>
            </div>
            {item.status === 'submitted' && (
              <button
                type="button"
                className="btn-secondary"
                onClick={() => withdraw(item.id)}
                disabled={withdrawingId !== null}
              >
                Withdraw
              </button>
            )}
          </li>
        ))}
      </ul>
    </section>
  );
}
