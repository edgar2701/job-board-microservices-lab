import { useCallback, useEffect, useId, useRef, useState, type FormEvent } from 'react';
import { ApiError } from '../lib/api';
import type { Job, SearchItem } from '../lib/types';
import { useSession } from '../state/session';

const PAGE_SIZE = 10;

export interface JobListProps {
  onOpen(id: string): void;
}

type Listed = Pick<Job, 'id' | 'title' | 'company' | 'location'>;

interface Row {
  id: string;
  title: string;
  company: string;
  location: string;
}

type View = { kind: 'plain' } | { kind: 'search'; q: string };

interface Part {
  rows: Row[];
  nextCursor: string | null;
  hasMore: boolean;
  offset: number;
}

interface ListState {
  view: View;
  rows: Row[];
  loaded: boolean;
  loading: boolean;
  error: string | null;
  nextCursor: string | null;
  offset: number;
  hasMore: boolean;
}

const EMPTY_STATE: ListState = {
  view: { kind: 'plain' },
  rows: [],
  loaded: false,
  loading: false,
  error: null,
  nextCursor: null,
  offset: 0,
  hasMore: false,
};

// The Problem detail when there is one, else the title; status 0 means no answer from the server.
function errorText(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status === 0) return 'No connection to the server';
    return error.detail !== '' ? error.detail : error.title;
  }
  return 'The list could not be loaded';
}

function toRow(item: Listed | SearchItem): Row {
  return { id: item.id, title: item.title, company: item.company, location: item.location };
}

export function JobList(props: JobListProps) {
  const { onOpen } = props;
  const { api } = useSession();
  const [state, setState] = useState<ListState>(EMPTY_STATE);
  const [draft, setDraft] = useState('');
  // Every new first page bumps the generation: an answer of an older request is ignored.
  const generation = useRef(0);
  // A ref, not only `loading`: two clicks in one tick must request one page.
  const busy = useRef(false);
  const inputId = useId();

  const startFirst = useCallback(
    (view: View): void => {
      const mine = ++generation.current;
      busy.current = true;
      setState({ ...EMPTY_STATE, view, loading: true });
      const load: Promise<Part> =
        view.kind === 'plain'
          ? api.listJobs({ limit: PAGE_SIZE }).then((page) => ({
              rows: page.items.map(toRow),
              nextCursor: page.next_cursor,
              hasMore: page.next_cursor !== null,
              offset: 0,
            }))
          : api.search({ q: view.q, limit: PAGE_SIZE, offset: 0 }).then((page) => ({
              rows: page.items.map(toRow),
              nextCursor: null,
              hasMore: page.items.length >= PAGE_SIZE,
              offset: PAGE_SIZE,
            }));
      load.then(
        (part) => {
          if (mine !== generation.current) return;
          busy.current = false;
          setState({
            view,
            rows: part.rows,
            loaded: true,
            loading: false,
            error: null,
            nextCursor: part.nextCursor,
            offset: part.offset,
            hasMore: part.hasMore,
          });
        },
        (caught: unknown) => {
          if (mine !== generation.current) return;
          busy.current = false;
          setState({ ...EMPTY_STATE, view, loaded: true, error: errorText(caught) });
        },
      );
    },
    [api],
  );

  // Loads the first page on mount. Cleanup (unmount, or the StrictMode double effect) makes late answers stale.
  useEffect(() => {
    startFirst({ kind: 'plain' });
    return () => {
      generation.current += 1;
      busy.current = false;
    };
  }, [startFirst]);

  function loadMore(): void {
    if (busy.current || !state.hasMore) return;
    const mine = generation.current;
    busy.current = true;
    setState((prev) => ({ ...prev, loading: true, error: null }));
    const { view, nextCursor, offset } = state;
    const load: Promise<Part> =
      view.kind === 'plain'
        ? api.listJobs({ limit: PAGE_SIZE, cursor: nextCursor }).then((page) => ({
            rows: page.items.map(toRow),
            nextCursor: page.next_cursor,
            hasMore: page.next_cursor !== null,
            offset,
          }))
        : api.search({ q: view.q, limit: PAGE_SIZE, offset }).then((page) => ({
            rows: page.items.map(toRow),
            nextCursor: null,
            hasMore: page.items.length >= PAGE_SIZE,
            offset: offset + PAGE_SIZE,
          }));
    load.then(
      (part) => {
        if (mine !== generation.current) return;
        busy.current = false;
        setState((prev) => ({
          ...prev,
          rows: [...prev.rows, ...part.rows],
          nextCursor: part.nextCursor,
          offset: part.offset,
          hasMore: part.hasMore,
          loading: false,
        }));
      },
      (caught: unknown) => {
        if (mine !== generation.current) return;
        busy.current = false;
        setState((prev) => ({ ...prev, loading: false, error: errorText(caught) }));
      },
    );
  }

  function onSubmit(event: FormEvent<HTMLFormElement>): void {
    event.preventDefault();
    const q = draft.trim();
    startFirst(q === '' ? { kind: 'plain' } : { kind: 'search', q });
  }

  const { rows, loaded, loading, error, hasMore } = state;

  return (
    <section className="jobs" aria-busy={loading}>
      <h2>Jobs</h2>
      <form className="search" onSubmit={onSubmit}>
        <label htmlFor={inputId}>Search</label>
        <input
          id={inputId}
          name="q"
          type="search"
          value={draft}
          onChange={(event) => setDraft(event.target.value)}
        />
        <button type="submit">Search</button>
      </form>
      {error !== null && (
        <p role="alert" className="form-error">
          {error}
        </p>
      )}
      {loading && rows.length === 0 && (
        <div className="skeleton-list" aria-hidden="true">
          <div className="skeleton-item">
            <div className="skeleton-line skeleton-line-title" />
            <div className="skeleton-line skeleton-line-meta" />
          </div>
          <div className="skeleton-item">
            <div className="skeleton-line skeleton-line-title" />
            <div className="skeleton-line skeleton-line-meta" />
          </div>
          <div className="skeleton-item">
            <div className="skeleton-line skeleton-line-title" />
            <div className="skeleton-line skeleton-line-meta" />
          </div>
        </div>
      )}
      {loaded && rows.length === 0 && error === null && <p className="empty-state">No results</p>}
      <ul className="job-list">
        {rows.map((row) => (
          <li key={row.id} className="job-item">
            <button type="button" className="job-title" onClick={() => onOpen(row.id)}>
              {row.title}
            </button>
            <p className="job-meta">
              <span>{row.company}</span> <span>{row.location}</span>
            </p>
          </li>
        ))}
      </ul>
      {hasMore && (
        <button type="button" className="btn-secondary" onClick={() => loadMore()} disabled={loading}>
          Load more
        </button>
      )}
    </section>
  );
}
