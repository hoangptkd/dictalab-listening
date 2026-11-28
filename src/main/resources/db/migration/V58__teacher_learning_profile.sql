ALTER TABLE teacher_sessions ADD COLUMN profile_applied BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE teacher_sessions ADD COLUMN summary_search TEXT;

CREATE TABLE teacher_profiles (
    user_id BIGINT PRIMARY KEY REFERENCES app_users(id) ON DELETE CASCADE,
    goal VARCHAR(500) NOT NULL DEFAULT '',
    goal_version BIGINT NOT NULL DEFAULT 0 CHECK (goal_version >= 0),
    onboarding_completed BOOLEAN NOT NULL DEFAULT FALSE,
    listening_level VARCHAR(16) NOT NULL DEFAULT 'UNASSESSED',
    speaking_level VARCHAR(16) NOT NULL DEFAULT 'UNASSESSED',
    interaction_level VARCHAR(16) NOT NULL DEFAULT 'UNASSESSED',
    foundation_level VARCHAR(16) NOT NULL DEFAULT 'UNASSESSED',
    topic VARCHAR(200),
    skill VARCHAR(40),
    strength VARCHAR(300),
    weakness VARCHAR(300),
    review VARCHAR(300),
    next_focus VARCHAR(300),
    last_observation_at TIMESTAMP WITH TIME ZONE,
    last_observation_session VARCHAR(36)
);

CREATE TABLE teacher_goal_requests (
    user_id BIGINT NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
    request_id VARCHAR(36) NOT NULL,
    input_hash VARCHAR(64) NOT NULL,
    result_goal VARCHAR(500) NOT NULL,
    result_version BIGINT NOT NULL,
    source_turn_id VARCHAR(36) REFERENCES teacher_turns(id) ON DELETE CASCADE,
    PRIMARY KEY (user_id, request_id)
);

CREATE TABLE teacher_skill_observations (
    session_id VARCHAR(36) NOT NULL REFERENCES teacher_sessions(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
    skill VARCHAR(40) NOT NULL,
    observed_level VARCHAR(16) NOT NULL,
    ended_at TIMESTAMP WITH TIME ZONE NOT NULL,
    context_code VARCHAR(32) NOT NULL,
    topic_key VARCHAR(64),
    evidence_key VARCHAR(64) NOT NULL,
    reason VARCHAR(300) NOT NULL,
    turn_id VARCHAR(36) NOT NULL REFERENCES teacher_turns(id) ON DELETE CASCADE,
    source_turn_id VARCHAR(36) REFERENCES teacher_turns(id) ON DELETE CASCADE,
    check_id VARCHAR(36) REFERENCES teacher_checks(id) ON DELETE CASCADE,
    PRIMARY KEY (session_id, skill)
);
CREATE INDEX teacher_observations_skill_idx ON teacher_skill_observations (user_id, skill, ended_at DESC, session_id DESC);

CREATE TABLE teacher_level_history (
    user_id BIGINT NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
    skill VARCHAR(40) NOT NULL,
    previous_level VARCHAR(16) NOT NULL,
    new_level VARCHAR(16) NOT NULL,
    changed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    session_id VARCHAR(36) NOT NULL,
    supporting_session_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (session_id, skill),
    CHECK (session_id <> supporting_session_id),
    FOREIGN KEY (session_id, skill) REFERENCES teacher_skill_observations(session_id, skill) ON DELETE CASCADE,
    FOREIGN KEY (supporting_session_id, skill) REFERENCES teacher_skill_observations(session_id, skill) ON DELETE CASCADE
);
CREATE INDEX teacher_level_history_owner_idx ON teacher_level_history (user_id, changed_at DESC, session_id DESC);
