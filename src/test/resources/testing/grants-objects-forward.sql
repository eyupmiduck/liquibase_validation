-- Parse-only fixture for the non-routine grant/rollback parity check.
REVOKE EXECUTE ON FUNCTION grants.f() FROM public;
GRANT EXECUTE ON FUNCTION grants.f() TO app_caller;
GRANT USAGE ON SCHEMA grants TO app_caller;
GRANT USAGE ON TYPE grants.color TO app_caller;
GRANT USAGE ON DOMAIN grants.clean_domain TO app_caller;
REVOKE ALL ON grants.widget FROM app_caller;
GRANT SELECT ON grants.widget TO app_caller;
GRANT USAGE ON SEQUENCE grants.widget_seq TO app_caller;
