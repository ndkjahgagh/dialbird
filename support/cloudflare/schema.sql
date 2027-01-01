CREATE TABLE IF NOT EXISTS cases (
    reference TEXT PRIMARY KEY NOT NULL,
    submitted TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    message TEXT NOT NULL CHECK (length(message) BETWEEN 1 AND 2000),
    email TEXT CHECK (email IS NULL OR length(email) BETWEEN 3 AND 254),
    diagnostics TEXT,
    relay_result TEXT,
    notification TEXT NOT NULL DEFAULT 'pending' CHECK(notification IN ('pending','accepted'))
);

CREATE INDEX IF NOT EXISTS cases_submitted ON cases(submitted);
