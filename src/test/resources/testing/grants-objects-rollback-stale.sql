-- Parse-only negative fixture: the schema revoke has no forward counterpart,
-- and the table grant is missing.
REVOKE EXECUTE ON FUNCTION grants.f() FROM app_caller;
GRANT EXECUTE ON FUNCTION grants.f() TO public;
REVOKE USAGE ON SCHEMA grants FROM app_caller;
REVOKE USAGE ON SCHEMA other FROM app_caller;
REVOKE USAGE ON TYPE grants.color FROM app_caller;
REVOKE USAGE ON DOMAIN grants.clean_domain FROM app_caller;
REVOKE SELECT ON grants.widget FROM app_caller;
REVOKE USAGE ON SEQUENCE grants.widget_seq FROM app_caller;
