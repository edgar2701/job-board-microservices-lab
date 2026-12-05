import { useEffect, useRef, useState } from 'react';
import { ApiError } from '../lib/api';
import type { Application, Job } from '../lib/types';
import { useSession } from '../state/session';

export interface JobDetailProps {
  id: string;
  onBack(): void;
}

type ApplyState = 'idle' | 'busy' | 'done' | 'applied';
// 'checking' while the candidate's applications load; 'failed' keeps Apply usable.
type CheckState = 'checking' | 'done' | 'failed';

// The API returns at most the newest 100 applications and has no cursor; an older one is caught by the 409 on apply.
const APPLICATIONS_LIMIT = 100;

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
  const { id, onBack } = props;
  const { api, claims } = useSession();
  const isCandidate = claims?.role === 'candidate';
  const [job, setJob] = useState<Job | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [applyState, setApplyState] = useState<ApplyState>('idle');
  const [applyError, setApplyError] = useState<string | null>(null);
  const [checkState, setCheckState] = useState<CheckState>('checking');
  // The status of the candidate's application to this job, when there is one.
  const [existing, setExisting] = useState<Application['status'] | null>(null);
  // Every job id bumps the generation: late answers for another job or after unmount are ignored.
  const generation = useRef(0);
  const applying = useRef(false);
  const headingRef = useRef<HTMLHeadingElement>(null);

  useEffect(() => {
    const mine = ++generation.current;
    applying.current = false;
    setJob(null);
    setLoadError(null);
    setApplyState('idle');
    setApplyError(null);
    setCheckState('checking');
    setExisting(null);
    // Promise.resolve keeps a synchronous throw of the client (an invalid id) inside the rejection path.
    Promise.resolve()
      .then(() => api.getJob(id))
      .then(
        (loaded) => {
          if (mine !== generation.current) return;
          setJob(loaded);
        },
        (caught: unknown) => {
          if (mine !== generation.current) return;
          setLoadError(errorText(caught));
        },
      );
    // Only a candidate has applications: a recruiter makes no such request.
    if (isCandidate) {
      Promise.resolve()
        .then(() => api.listMyApplications(APPLICATIONS_LIMIT))
        .then(
          (list) => {
            if (mine !== generation.current) return;
            setExisting(list.find((application) => application.job_id === id)?.status ?? null);
            setCheckState('done');
          },
          () => {
            if (mine !== generation.current) return;
            setCheckState('failed');
          },
        );
    }
    return () => {
      generation.current += 1;
      applying.current = false;
    };
  }, [api, id, isCandidate]);

  // Focus moves to the title when the job is shown.
  useEffect(() => {
    if (job !== null) headingRef.current?.focus();
  }, [job]);

  function onApply(): void {
    if (applying.current || applyState !== 'idle' || checkState === 'checking' || existing !== null) return;
    applying.current = true;
    const mine = generation.current;
    setApplyState('busy');
    setApplyError(null);
    Promise.resolve()
      .then(() => api.apply(id))
      .then(
        () => {
          if (mine !== generation.current) return;
          applying.current = false;
          setApplyState('done');
        },
        (caught: unknown) => {
          if (mine !== generation.current) return;
          applying.current = false;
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
    if (applyState === 'done') return { label: 'Application sent', disabled: true };
    if (applyState === 'applied') return { label: 'Already applied', disabled: true };
    if (applyState === 'busy') return { label: 'Apply', disabled: true };
    if (checkState === 'checking') return { label: 'Checking…', disabled: true };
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
