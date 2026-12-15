-- Parse-only fixture for a project whose default privileges keep routines
-- revoked from PUBLIC, so its grant rollback only removes the caller grant.
REVOKE EXECUTE ON FUNCTION grants.a(integer) FROM app_caller;
