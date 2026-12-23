-- Flyway callback, runs as the schema owner after every migrate.
-- The default privileges give the application role data access to every table the owner creates,
-- including Flyway's own history table. The application must not be able to change it.
REVOKE ALL ON TABLE flyway_schema_history FROM "${app_role}";

-- Security events may be read and added, never changed or removed. ALL first: that also takes back
-- what the default privileges gave and anything granted by mistake later.
REVOKE ALL ON TABLE security_events FROM "${app_role}";
GRANT SELECT, INSERT ON TABLE security_events TO "${app_role}";
