CREATE TABLE teacher_sessions (
    id VARCHAR(36) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
    start_request VARCHAR(36) NOT NULL,
    start_fingerprint VARCHAR(64) NOT NULL,
    mode VARCHAR(10) NOT NULL CHECK (mode IN ('TEACHER', 'FREE')),
    topic VARCHAR(200) NOT NULL DEFAULT '',
    skill VARCHAR(40),
    role_context VARCHAR(220) NOT NULL DEFAULT '',
    phase VARCHAR(20) NOT NULL,
    current_turn VARCHAR(36),
    next_seq INTEGER NOT NULL DEFAULT 1,
    started_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_seen TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ended_at TIMESTAMP WITH TIME ZONE,
    close_reason VARCHAR(20),
    summary TEXT,
    summary_status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    summary_claimed_at TIMESTAMP WITH TIME ZONE,
    UNIQUE (user_id, start_request)
);

CREATE INDEX teacher_sessions_history_idx ON teacher_sessions (user_id, ended_at DESC, id DESC);
CREATE INDEX teacher_sessions_recovery_idx ON teacher_sessions (phase, last_seen, summary_status);

CREATE TABLE teacher_turns (
    id VARCHAR(36) PRIMARY KEY,
    session_id VARCHAR(36) NOT NULL REFERENCES teacher_sessions(id) ON DELETE CASCADE,
    turn_seq INTEGER NOT NULL,
    role VARCHAR(10) NOT NULL CHECK (role IN ('TEACHER', 'LEARNER')),
    status VARCHAR(20) NOT NULL,
    input_request VARCHAR(36),
    input_fingerprint VARCHAR(64),
    turn_text TEXT,
    language VARCHAR(2),
    card TEXT,
    suggest_end BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (session_id, turn_seq),
    UNIQUE (session_id, input_request)
);

CREATE TABLE teacher_checks (
    id VARCHAR(36) PRIMARY KEY,
    session_id VARCHAR(36) NOT NULL REFERENCES teacher_sessions(id) ON DELETE CASCADE,
    source_turn VARCHAR(36) NOT NULL UNIQUE REFERENCES teacher_turns(id) ON DELETE CASCADE,
    status VARCHAR(20) NOT NULL,
    private_payload TEXT NOT NULL,
    resolve_request VARCHAR(36),
    resolve_fingerprint VARCHAR(64),
    answer TEXT,
    feedback TEXT,
    UNIQUE (session_id, resolve_request)
);
