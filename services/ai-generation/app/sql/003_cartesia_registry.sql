CREATE TABLE public.ai_cartesia_keys (
    id VARCHAR(64) PRIMARY KEY CHECK (id ~ '^[a-zA-Z0-9_-]{1,64}$'),
    name VARCHAR(120) NOT NULL CHECK (length(btrim(name)) > 0),
    api_key_ciphertext VARCHAR(2000) NOT NULL,
    api_key_fingerprint BYTEA NOT NULL UNIQUE CHECK (octet_length(api_key_fingerprint) = 32),
    version UUID NOT NULL,
    priority INTEGER NOT NULL CHECK (priority >= 0),
    enabled BOOLEAN NOT NULL,
    exhausted_at TIMESTAMPTZ,
    retry_at TIMESTAMPTZ,
    probe_token UUID,
    probe_until TIMESTAMPTZ,
    CHECK ((exhausted_at IS NULL) = (retry_at IS NULL)),
    CHECK ((probe_token IS NULL) = (probe_until IS NULL)),
    CHECK (probe_token IS NULL OR exhausted_at IS NOT NULL)
);

CREATE TABLE public.ai_cartesia_management (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    revision BIGINT NOT NULL DEFAULT 0,
    checksum VARCHAR(64) NOT NULL
);

CREATE TABLE public.ai_cartesia_audit (
    id BIGSERIAL PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    actor_id BIGINT NOT NULL,
    key_id VARCHAR(64) NOT NULL,
    action VARCHAR(32) NOT NULL,
    changes JSONB NOT NULL
);

-- Runtime can only claim a due probe and report its result or a fresh quota exhaustion.
CREATE FUNCTION public.ai_cartesia_claim_probe(key_id TEXT, key_version UUID, lease UUID)
RETURNS BOOLEAN LANGUAGE SQL SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    UPDATE public.ai_cartesia_keys
       SET probe_token = lease, probe_until = statement_timestamp() + INTERVAL '3 minutes'
     WHERE id = key_id AND version = key_version AND enabled AND lease IS NOT NULL
       AND retry_at <= statement_timestamp()
       AND (probe_until IS NULL OR probe_until <= statement_timestamp())
    RETURNING TRUE;
$$;

CREATE FUNCTION public.ai_cartesia_record_result(key_id TEXT, key_version UUID, lease UUID,
                                                renew_at TIMESTAMPTZ, recovered BOOLEAN)
RETURNS BOOLEAN LANGUAGE SQL SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    UPDATE public.ai_cartesia_keys
       SET exhausted_at = CASE WHEN recovered THEN NULL ELSE statement_timestamp() END,
           retry_at = CASE WHEN recovered THEN NULL WHEN renew_at > statement_timestamp() THEN renew_at
                           ELSE statement_timestamp() + INTERVAL '24 hours' END,
           probe_token = NULL, probe_until = NULL
     WHERE id = key_id AND version = key_version AND enabled
       AND ((lease IS NULL AND NOT recovered AND exhausted_at IS NULL)
            OR (probe_token = lease AND probe_until > statement_timestamp()))
    RETURNING TRUE;
$$;

REVOKE ALL ON public.ai_cartesia_keys, public.ai_cartesia_management, public.ai_cartesia_audit FROM PUBLIC;
REVOKE ALL ON SEQUENCE public.ai_cartesia_audit_id_seq FROM PUBLIC;
REVOKE ALL ON FUNCTION public.ai_cartesia_claim_probe(TEXT, UUID, UUID),
    public.ai_cartesia_record_result(TEXT, UUID, UUID, TIMESTAMPTZ, BOOLEAN) FROM PUBLIC;
