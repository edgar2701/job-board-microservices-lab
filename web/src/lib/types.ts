// Shapes of the JSON the gateway returns. Every id and date is a string.

export type Role = 'candidate' | 'recruiter';

export interface Job {
  id: string;
  owner_id: string;
  title: string;
  description: string;
  company: string;
  location: string;
  status: string;
  created_at: string;
  closed_at: string | null;
}

export interface JobPage {
  items: Job[];
  next_cursor: string | null;
}

export interface SearchItem {
  id: string;
  title: string;
  company: string;
  location: string;
  created_at: string;
  score: number;
}

export interface SearchPage {
  items: SearchItem[];
  limit: number;
  offset: number;
}

// GET /users/{id} for a caller who does not own the profile: the public fields only, never `email`
// (docs/openapi/users.yaml, PublicUser).
export interface PublicUser {
  id: string;
  display_name: string;
  bio: string | null;
  created_at: string;
  updated_at: string;
}

export interface Application {
  id: string;
  job_id: string;
  candidate_id: string;
  recruiter_id: string;
  status: 'submitted' | 'accepted' | 'rejected' | 'withdrawn';
  created_at: string;
  updated_at: string;
}

export type NotificationType = 'application.submitted' | 'application.accepted' | 'application.rejected' | 'application.withdrawn';

export interface AppNotification {
  id: string;
  type: NotificationType;
  recipient_id: string;
  actor_id: string;
  actor_name: string | null;
  application_id: string;
  job_id: string;
  created_at: string;
  read_at: string | null;
  emailed_at: string | null;
}

export interface NotificationPage {
  items: AppNotification[];
  next_cursor: string | null;
}
