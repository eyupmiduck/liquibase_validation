-- Parse-only mirror of grants-objects-forward.sql.
REVOKE EXECUTE ON FUNCTION grants.f() FROM app_caller;
GRANT EXECUTE ON FUNCTION grants.f() TO public;
REVOKE USAGE ON SCHEMA grants FROM app_caller;
REVOKE USAGE ON TYPE grants.color FROM app_caller;
REVOKE USAGE ON DOMAIN grants.clean_domain FROM app_caller;
REVOKE SELECT, INSERT, UPDATE, DELETE ON grants.widget FROM app_caller;
REVOKE USAGE ON SEQUENCE grants.widget_seq FROM app_caller;
