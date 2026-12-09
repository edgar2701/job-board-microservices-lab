import { useEffect, useRef, useState } from 'react';
import { ApiError } from '../lib/api';
import type { Application, Job } from '../lib/types';
import { useSession } from '../state/session';

export interface JobDetailProps {
  id: string;
  onBack(): void;
  applications?: {
    items: Application[];
    loaded: boolean;
    failed: boolean;
    // Reloads the candidate's list now: after a successful Apply, and after a failed one (T5).
    onApplied(): void;
  };
}

type ApplyState = 'idle' | 'busy' | 'done' | 'applied';

// Label of the disabled button for a job the candidate already has an application for.
const EXISTING_LABEL: Record<Application['status'], string> = {
  submitted: 'Already applied',
  accepted: 'Already applied: accepted',
  rejected: 'Already applied: rejected',
  withdrawn: 'Application withdrawn',
};

// The Problem detail when there is one (a 409 shows its detail), else the title.
function errorText(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status === 0) return 'No connection to the server';
    return error.detail !== '' ? error.detail : error.title;
  }
  return 'The request could not be completed';
}

// A 409 for "already applied" switches the button; the other 409 (job closed) is shown as an error.
function isAlreadyApplied(error: unknown): boolean {
  return error instanceof ApiError && error.status === 409 && /already applied/i.test(error.detail);
}

export function JobDetail(props: JobDetailProps) {
  const { id, onBack, applications } = props;
  const { api, claims } = useSession();
  const isCandidate = claims?.role === 'candidate';
  const [job, setJob] = useState<Job | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [applyState, setApplyState] = useState<ApplyState>('idle');
  const [applyError, setApplyError] = useState<string | null>(null);
  // Every job id bumps the generation: late answers for another job or after unmount are ignored.
  const jobGeneration = useRef(0);
  // Separate generation for apply actions: an apply response only applies if it is the latest.
  const applyGeneration = useRef(0);
  const applying = useRef(false);
  const headingRef = useRef<HTMLHeadingElement>(null);

  useEffect(() => {
    const mine = ++jobGeneration.current;
    // An Apply answer for the previous job must not change this one: the apply generation moves with the job too.
    applyGeneration.current += 1;
    applying.current = false;
    setJob(null);
    setLoadError(null);
    setApplyState('idle');
    setApplyError(null);
    // Promise.resolve keeps a synchronous throw of the client (an invalid id) inside the rejection path.
    Promise.resolve()
      .then(() => api.getJob(id))
      .then(
        (loaded) => {
          if (mine !== jobGeneration.current) return;
          setJob(loaded);
        },
        (caught: unknown) => {
          if (mine !== jobGeneration.current) return;
          setLoadError(errorText(caught));
        },
      );
    return () => {
      jobGeneration.current += 1;
      applying.current = false;
    };
  }, [api, id]);

  // The status of this job's application, from the list the parent holds. Derived, not stored: the label follows the
  // list in the same render, so it never shows a status one render behind.
  const existing: Application['status'] | null = applications?.loaded
    ? (applications.items.find((application) => application.job_id === id)?.status ?? null)
    : null;

  // Focus moves to the title when the job is shown.
  useEffect(() => {
    if (job !== null) headingRef.current?.focus();
  }, [job]);

  function onApply(): void {
    if (applying.current || applyState !== 'idle' || existing !== null) return;
    applying.current = true;
    const mine = ++applyGeneration.current;
    setApplyState('busy');
    setApplyError(null);
    Promise.resolve()
      .then(() => api.apply(id))
      .then(
        () => {
          if (mine !== applyGeneration.current) return;
          applying.current = false;
          setApplyState('done');
          applications?.onApplied();
        },
        (caught: unknown) => {
          if (mine !== applyGeneration.current) return;
          applying.current = false;
          // T5: a failed Apply reloads the list too, so the label shows the server's real status (for a 409, the other one).
          applications?.onApplied();
          if (isAlreadyApplied(caught)) {
            setApplyState('applied');
            return;
          }
          setApplyState('idle');
          setApplyError(errorText(caught));
        },
      );
  }

  // The label and state of the Apply button, in the order that decides what the candidate sees.
  function applyButton(): { label: string; disabled: boolean } {
    // After our own Apply, or a 409 for an application we did not see: the label follows the status the list has now,
    // so a change made elsewhere (withdrawn, accepted…) shows instead of a stale "Application sent".
    if (applyState === 'done') {
      if (existing === null || existing === 'submitted') return { label: 'Application sent', disabled: true };
      return { label: EXISTING_LABEL[existing], disabled: true };
    }
    if (applyState === 'applied') {
      if (existing === null) return { label: 'Already applied', disabled: true };
      return { label: EXISTING_LABEL[existing], disabled: true };
    }
    if (applyState === 'busy') return { label: 'Apply', disabled: true };
    if (!applications || !applications.loaded) return { label: 'Checking…', disabled: true };
    if (existing !== null) return { label: EXISTING_LABEL[existing], disabled: true };
    return { label: 'Apply', disabled: false };
  }

  const apply = applyButton();

  return (
    <section className="job-detail panel-enter" aria-busy={job === null && loadError === null}>
      <button type="button" className="btn-secondary" onClick={() => onBack()}>
        Back
      </button>
      {loadError !== null && (
        <p role="alert" className="form-error">
          {loadError}
        </p>
      )}
      {job === null && loadError === null && (
        <>
          <p className="visually-hidden">Loading…</p>
          <div className="skeleton-list" aria-hidden="true">
            <div className="skeleton-line skeleton-line-title" />
            <div className="skeleton-line skeleton-line-meta" />
            <div className="skeleton-line skeleton-line-body" />
            <div className="skeleton-line skeleton-line-body" />
          </div>
        </>
      )}
      {job !== null && (
        <>
          <h2 ref={headingRef} tabIndex={-1}>
            {job.title}
          </h2>
          <p className="job-meta">
            <span>{job.company}</span> <span>{job.location}</span>
          </p>
          <p className="job-description">{job.description}</p>
          {isCandidate && (
            <>
              <button type="button" onClick={() => onApply()} disabled={apply.disabled}>
                {apply.label}
              </button>
              {applyError !== null && (
                <p role="alert" className="form-error">
                  {applyError}
                </p>
              )}
            </>
          )}
        </>
      )}
    </section>
  );
}
