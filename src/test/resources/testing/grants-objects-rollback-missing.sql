-- Parse-only negative fixture: the schema and table grants are not revoked.
REVOKE EXECUTE ON FUNCTION grants.f() FROM app_caller;
GRANT EXECUTE ON FUNCTION grants.f() TO public;
REVOKE USAGE ON TYPE grants.color FROM app_caller;
REVOKE USAGE ON DOMAIN grants.clean_domain FROM app_caller;
REVOKE USAGE ON SEQUENCE grants.widget_seq FROM app_caller;
