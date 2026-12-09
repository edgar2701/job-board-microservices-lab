import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError } from '../lib/api';
import type { Application, Job, PublicUser } from '../lib/types';
import { useSession } from '../state/session';

export interface ApplicationReviewProps {
  applicationId: string;
  refreshKey?: number;
  onClose(): void;
}

// The applicant and the job are looked up on their own: a failure here shows a fallback and never blocks Accept or Reject.
type Lookup<T> = { state: 'loading' } | { state: 'ready'; value: T } | { state: 'missing' } | { state: 'failed' };

// 404 means nothing is stored under that id; any other failure is a failed lookup.
function lookupFailure<T>(error: unknown): Lookup<T> {
  return error instanceof ApiError && error.status === 404 ? { state: 'missing' } : { state: 'failed' };
}

// The Problem detail when there is one, else the title; status 0 means no answer from the server.
function errorText(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status === 0) return 'No connection to the server';
    return error.detail !== '' ? error.detail : error.title;
  }
  return 'The request could not be completed';
}

// Every value is plain text: React escapes it, so a name or title with markup shows literally.
function ApplicantLine({ applicant }: { applicant: Lookup<PublicUser> }) {
  switch (applicant.state) {
    case 'loading':
      return <p className="applicant-line">Loading applicant…</p>;
    case 'ready':
      return (
        <div className="applicant-line">
          <p className="applicant-name">{applicant.value.display_name}</p>
          {applicant.value.bio !== null && <p className="applicant-bio">{applicant.value.bio}</p>}
        </div>
      );
    case 'missing':
      return <p className="applicant-line">No profile for this applicant yet.</p>;
    case 'failed':
      return <p className="applicant-line">The applicant&apos;s profile could not be loaded.</p>;
  }
}

function JobLine({ job }: { job: Lookup<Job> }) {
  switch (job.state) {
    case 'loading':
      return <p className="job-line">Loading job…</p>;
    case 'ready':
      return <p className="job-line">{`Job: ${job.value.title}`}</p>;
    case 'missing':
      return <p className="job-line">The job was not found.</p>;
    case 'failed':
      return <p className="job-line">The job could not be loaded.</p>;
  }
}

export function ApplicationReview(props: ApplicationReviewProps) {
  const { applicationId, onClose, refreshKey } = props;
  const { api } = useSession();
  const [application, setApplication] = useState<Application | null>(null);
  const [applicant, setApplicant] = useState<Lookup<PublicUser>>({ state: 'loading' });
  const [job, setJob] = useState<Lookup<Job>>({ state: 'loading' });
  const [error, setError] = useState<string | null>(null);
  const [decisionError, setDecisionError] = useState<string | null>(null);
  const [deciding, setDeciding] = useState(false);
  const status = application?.status ?? null;
  // Every load and every application id bumps the generation: an answer of an older one is ignored.
  const generation = useRef(0);
  // Separate generation for reloads triggered by refreshKey: a reload never touches inFlight or deciding.
  const reloadGeneration = useRef(0);
  // True once a reload of this application has answered: the older initial load must not overwrite it then.
  const reloadAnswered = useRef(false);
  // True once the applicant and job lookups have been started for this application (by the initial load or a recovery).
  const detailsRequested = useRef(false);
  const inFlight = useRef(false);
  const headingRef = useRef<HTMLHeadingElement>(null);

  // The profile and the job title follow the same generation rule as the application itself.
  const loadDetails = useCallback(
    (mine: number, found: Application): void => {
      Promise.resolve()
        .then(() => api.getUser(found.candidate_id))
        .then(
          (user) => {
            if (mine !== generation.current) return;
            setApplicant({ state: 'ready', value: user });
          },
          (caught: unknown) => {
            if (mine !== generation.current) return;
            setApplicant(lookupFailure(caught));
          },
        );
      Promise.resolve()
        .then(() => api.getJob(found.job_id))
        .then(
          (answer) => {
            if (mine !== generation.current) return;
            setJob({ state: 'ready', value: answer });
          },
          (caught: unknown) => {
            if (mine !== generation.current) return;
            setJob(lookupFailure(caught));
          },
        );
    },
    [api],
  );

  // Effect 1: load by id (deps [api, applicationId]) — resets everything, bumps generation.
  useEffect(() => {
    const mine = ++generation.current;
    inFlight.current = false;
    setApplication(null);
    setApplicant({ state: 'loading' });
    setJob({ state: 'loading' });
    setError(null);
    setDeciding(false);
    setDecisionError(null);
    // A reload that answers before this load does (refreshKey) must not be overwritten by this older answer.
    reloadAnswered.current = false;
    detailsRequested.current = false;
    Promise.resolve()
      .then(() => api.getApplication(applicationId))
      .then(
        (answer) => {
          if (mine !== generation.current) return;
          // Set unless a reload already answered (that answer is newer); a failed reload leaves this one in place.
          if (!reloadAnswered.current) setApplication(answer);
          if (!detailsRequested.current) {
            detailsRequested.current = true;
            loadDetails(mine, answer);
          }
        },
        (caught: unknown) => {
          if (mine !== generation.current) return;
          setError(errorText(caught));
        },
      );
    return () => {
      generation.current += 1;
      inFlight.current = false;
    };
  }, [api, applicationId, loadDetails]);

  // Effect 2: reload (deps [api, applicationId, refreshKey]) — bumps reloadGeneration, only updates application.
  // Does NOT touch inFlight, deciding, or generation. The mount run and an id change are left to effect 1 (which
  // loads the application), so a mount fires one getApplication, and only a refreshKey change reloads.
  const seen = useRef({ applicationId, refreshKey });
  useEffect(() => {
    if (seen.current.applicationId !== applicationId) {
      seen.current = { applicationId, refreshKey };
      return;
    }
    if (seen.current.refreshKey === refreshKey) return;
    seen.current = { applicationId, refreshKey };
    const mine = ++reloadGeneration.current;
    Promise.resolve()
      .then(() => api.getApplication(applicationId))
      .then(
        (answer) => {
          if (mine !== reloadGeneration.current) return;
          reloadAnswered.current = true;
          setApplication(answer);
          // A reload that succeeds after the initial load failed completes the view: its error clears and the lookups start.
          if (!detailsRequested.current) {
            detailsRequested.current = true;
            setError(null);
            loadDetails(generation.current, answer);
          }
        },
        () => {
          // A failed reload is silent: keep the current state and wait for the next reload or own action.
        },
      );
  }, [api, applicationId, refreshKey]);

  // Focus moves to the heading when the review is shown.
  useEffect(() => {
    headingRef.current?.focus();
  }, []);

  function decide(decision: 'accepted' | 'rejected'): void {
    if (inFlight.current || status !== 'submitted') return;
    inFlight.current = true;
    const mine = generation.current;
    setDeciding(true);
    setDecisionError(null);
    Promise.resolve()
      .then(() => api.decide(applicationId, decision))
      .then(
        (answer) => {
          if (mine !== generation.current) return;
          inFlight.current = false;
          setDeciding(false);
          // Own action: any reload still in flight is now older than this decision and must not overwrite it (reloadNow).
          reloadGeneration.current += 1;
          setApplication(answer);
        },
        (caught: unknown) => {
          if (mine !== generation.current) return;
          inFlight.current = false;
          setDeciding(false);
          if (caught instanceof ApiError && caught.status === 409) {
            // A 409 means the status changed under us: say so, and reload it so the real status shows.
            setDecisionError(errorText(caught));
            const rgen = ++reloadGeneration.current;
            api.getApplication(applicationId).then(
              (ans) => {
                if (rgen !== reloadGeneration.current) return;
                setApplication(ans);
              },
              () => {},
            );
          } else {
            setDecisionError(errorText(caught));
          }
        },
      );
  }

  return (
    <section className="application-review panel-enter" aria-busy={status === null && error === null && decisionError === null}>
      <h2 ref={headingRef} tabIndex={-1}>
        Review application
      </h2>
      {error !== null && (
        <p role="alert" className="form-error">
          {error}
        </p>
      )}
      {decisionError !== null && (
        <p role="alert" className="form-error">
          {decisionError}
        </p>
      )}
      {status === null && error === null && decisionError === null && (
        <>
          <p className="visually-hidden">Loading…</p>
          <div className="skeleton-list" aria-hidden="true">
            <div className="skeleton-line skeleton-line-meta" />
          </div>
        </>
      )}
      {status !== null && <p className={`status-pill status-pill-${status}`}>{`Status: ${status}`}</p>}
      {status !== null && (
        <div className="review-details">
          <JobLine job={job} />
          <ApplicantLine applicant={applicant} />
        </div>
      )}
      <div className="review-actions">
        <button type="button" onClick={() => decide('accepted')} disabled={status !== 'submitted' || deciding}>
          Accept
        </button>
        <button
          type="button"
          className="btn-secondary"
          onClick={() => decide('rejected')}
          disabled={status !== 'submitted' || deciding}
        >
          Reject
        </button>
        <button type="button" className="btn-ghost" onClick={() => onClose()}>
          Close
        </button>
      </div>
    </section>
  );
}
