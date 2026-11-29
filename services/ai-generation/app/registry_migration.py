"""Operator-only migration/snapshot helpers for the private AI registry."""
import hashlib
from pathlib import Path
from uuid import uuid4

from psycopg import sql

from .provider_registry import connect, decrypt_key, encode_cartesia_key, registry_target, validate_endpoint

SCHEMA = Path(__file__).with_name("sql") / "001_provider_registry.sql"
CARTESIA_SCHEMA = SCHEMA.with_name("003_cartesia_registry.sql")


def schema_checksum():
    # Git checkouts on Windows may use CRLF; the logical migration stays identical.
    return hashlib.sha256(SCHEMA.read_text(encoding="utf-8").encode()).hexdigest()


def identity(db):
    return db.execute("SELECT current_database() AS database, current_user AS role, "
        "inet_server_addr()::text AS server, inet_server_port() AS port").fetchone()


def restricted_role(db):
    row = db.execute("""SELECT rolsuper,rolcreatedb,rolcreaterole,rolreplication,rolbypassrls,
        EXISTS(SELECT 1 FROM pg_roles parent WHERE parent.rolname<>current_user
            AND pg_has_role(current_user,parent.oid,'MEMBER')
            AND (parent.rolsuper OR parent.rolcreatedb OR parent.rolcreaterole
                 OR parent.rolreplication OR parent.rolbypassrls)) AS elevated_membership
        FROM pg_roles WHERE rolname=current_user""").fetchone()
    if not row or any(row.values()):
        raise ValueError("private registry requires a restricted database role")


def verify_private(db, *, runtime=False):
    restricted_role(db)
    versions = db.execute("SELECT version,checksum FROM ai_registry_schema ORDER BY version").fetchall()
    if versions != [{"version": 1, "checksum": schema_checksum()}]:
        raise ValueError("private registry migration checksum mismatch")
    if runtime:
        if db.execute("""SELECT EXISTS(SELECT 1 FROM pg_roles parent WHERE parent.rolname<>current_user
                AND parent.rolname<>'rds_iam'
                AND pg_has_role(current_user,parent.oid,'MEMBER')) AS allowed""").fetchone()["allowed"]:
            # rds_iam enables authentication only; all data/owner role memberships remain forbidden.
            raise ValueError("private registry runtime role must not have role memberships")
        writable = db.execute("""SELECT
            has_database_privilege(current_user,current_database(),'CREATE') OR
            EXISTS(SELECT 1 FROM pg_database WHERE datname=current_database()
                AND datdba=(SELECT oid FROM pg_roles WHERE rolname=current_user)) OR
            EXISTS(SELECT 1 FROM pg_namespace WHERE nspname !~ '^pg_' AND nspname<>'information_schema'
                AND (has_schema_privilege(current_user,oid,'CREATE')
                    OR nspowner=(SELECT oid FROM pg_roles WHERE rolname=current_user))) OR
            EXISTS(SELECT 1 FROM pg_class WHERE oid IN (
                'public.ai_provider_pools'::regclass,'public.ai_provider_accounts'::regclass,'public.ai_registry_schema'::regclass,
                to_regclass('public.ai_cartesia_keys'),to_regclass('public.ai_cartesia_management'),to_regclass('public.ai_cartesia_audit'))
                AND (has_table_privilege(current_user,oid,'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,SELECT WITH GRANT OPTION')
                    OR has_any_column_privilege(current_user,oid,'INSERT,UPDATE,REFERENCES,SELECT WITH GRANT OPTION')
                    OR relowner=(SELECT oid FROM pg_roles WHERE rolname=current_user))) AS allowed""").fetchone()
        if writable["allowed"]:
            raise ValueError("private registry runtime role must be read-only")


def initialize(dsn):
    with connect(dsn, readonly=False) as db:
        restricted_role(db)
        db.execute("SELECT pg_advisory_xact_lock(6028102801)")
        if db.execute("SELECT to_regclass('ai_registry_schema') AS name").fetchone()["name"]:
            verify_private(db)
            return
        if db.execute("SELECT 1 FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema') LIMIT 1").fetchone():
            raise ValueError("private registry initialization requires an empty database")
        db.execute(SCHEMA.read_text(encoding="utf-8"))
        db.execute("CREATE TABLE ai_registry_schema (version INTEGER PRIMARY KEY, checksum VARCHAR(64) NOT NULL)")
        db.execute("REVOKE ALL ON ai_registry_schema FROM PUBLIC")
        db.execute("INSERT INTO ai_registry_schema VALUES (1,%s)", (schema_checksum(),))


def initialize_cartesia(dsn, runtime_dsn, manager_dsn=None, *, master=None, seed_keys=()):
    """Owner-only migration and atomic first-install legacy key import."""
    migration = CARTESIA_SCHEMA.read_text(encoding="utf-8")
    checksum = hashlib.sha256(migration.encode()).hexdigest()
    with connect(dsn, readonly=False) as db:
        verify_private(db)
        owner = identity(db)

        def role(target_dsn, *, runtime=False):
            if registry_target(target_dsn) != registry_target(dsn):
                raise ValueError("Cartesia roles must use the same private registry database")
            with connect(target_dsn) as target:
                if runtime:
                    verify_private(target, runtime=True)
                else:
                    restricted_role(target)
                target_id = identity(target)
            if target_id["role"] == owner["role"] or any(
                    target_id[key] != owner[key] for key in ("database", "server", "port")):
                raise ValueError("Cartesia roles must be restricted, distinct roles on the same database")
            return target_id["role"]

        runtime_role = role(runtime_dsn, runtime=True)
        manager_role = role(manager_dsn) if manager_dsn else None
        if runtime_role == manager_role:
            raise ValueError("Cartesia manager must use a distinct role from runtime")
        db.execute("SELECT pg_advisory_xact_lock(6028102803)")
        existing = db.execute("SELECT to_regclass('public.ai_cartesia_management') AS name").fetchone()["name"]
        if existing:
            if db.execute("SELECT checksum FROM public.ai_cartesia_management WHERE singleton=1").fetchone() != {"checksum": checksum}:
                raise ValueError("Cartesia registry migration checksum mismatch")
        else:
            db.execute(migration)
            db.execute("INSERT INTO public.ai_cartesia_management(singleton, revision, checksum) VALUES(1,%s,%s)",
                (int(bool(seed_keys)), checksum))
            for priority, seed in enumerate(seed_keys):
                if set(seed) != {"id", "name", "apiKey"} or not all(isinstance(value, str) for value in seed.values()):
                    raise ValueError("Invalid Cartesia seed entry")
                key_id, name = seed["id"], seed["name"].strip()
                ciphertext, fingerprint = encode_cartesia_key(master, key_id, seed["apiKey"])
                db.execute("""INSERT INTO public.ai_cartesia_keys(id,name,api_key_ciphertext,api_key_fingerprint,version,priority,enabled)
                    VALUES (%s,%s,%s,%s,%s,%s,TRUE)""", (key_id, name, ciphertext, fingerprint, uuid4(), priority))
                db.execute("""INSERT INTO public.ai_cartesia_audit(actor_id,key_id,action,changes)
                    VALUES (0,%s,'created','{"apiKey":"added"}')""", (key_id,))

        runtime_role = sql.Identifier(runtime_role)
        # A custom-format backup may be restored without ACLs, which restores PUBLIC EXECUTE by default.
        db.execute("""REVOKE ALL ON FUNCTION public.ai_cartesia_claim_probe(TEXT, UUID, UUID),
            public.ai_cartesia_record_result(TEXT, UUID, UUID, TIMESTAMPTZ, BOOLEAN) FROM PUBLIC""")
        db.execute(sql.SQL("GRANT SELECT ON public.ai_cartesia_keys TO {}").format(runtime_role))
        db.execute(sql.SQL("""GRANT EXECUTE ON FUNCTION public.ai_cartesia_claim_probe(TEXT, UUID, UUID),
            public.ai_cartesia_record_result(TEXT, UUID, UUID, TIMESTAMPTZ, BOOLEAN) TO {}""").format(runtime_role))
        if manager_role:
            manager_role = sql.Identifier(manager_role)
            db.execute(sql.SQL("GRANT SELECT,INSERT,UPDATE,DELETE ON public.ai_cartesia_keys TO {}").format(manager_role))
            db.execute(sql.SQL("GRANT SELECT(singleton, revision), UPDATE(revision) ON public.ai_cartesia_management TO {}").format(manager_role))
            db.execute(sql.SQL("GRANT INSERT ON public.ai_cartesia_audit TO {}").format(manager_role))
            db.execute(sql.SQL("GRANT USAGE ON SEQUENCE public.ai_cartesia_audit_id_seq TO {}").format(manager_role))
    return not existing, len(seed_keys) if not existing else 0


def snapshot(db, master):
    """Preserve account enable flags even when their pool is disabled; no runtime masking."""
    from .config import GeminiSource
    pools = db.execute("SELECT platform,default_model,global_rpm_limit,global_rpd_limit,enabled "
        "FROM ai_provider_pools ORDER BY platform").fetchall()
    rows = db.execute("SELECT * FROM ai_provider_accounts ORDER BY id").fetchall()
    accounts = []
    for row in rows:
        validate_endpoint(row["platform"], row["endpoint"])
        accounts.append(GeminiSource(id=row["id"], platform=row["platform"], project_id=row["account_id"],
            model=row["model"], url=row["endpoint"], api_key=decrypt_key(master, row),
            rpm_limit=row["rpm_limit"], operating_rpm=row["operating_rpm"], tpm_limit=row["tpm_limit"],
            rpd_limit=row["rpd_limit"], priority=row["priority"], enabled=row["enabled"]).model_dump())
    return {"pools": pools, "accounts": accounts}
