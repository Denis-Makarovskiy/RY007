-- Петля обратной связи: события работы функций (успех или сбой с причиной).
CREATE TABLE feature_event(
  id TEXT PRIMARY KEY,
  feature TEXT NOT NULL,                      -- enroll | policy | signals
  outcome TEXT NOT NULL CHECK(outcome IN ('success', 'failure')),
  reason TEXT,
  family_id TEXT,
  device_id TEXT,
  count INTEGER NOT NULL DEFAULT 1,
  created_at TEXT NOT NULL
);
CREATE INDEX feature_event_idx ON feature_event(feature, outcome, created_at);
