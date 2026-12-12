-- Flyway callback, runs as the schema owner after every migrate.
-- The default privileges give the application role data access to every table the owner creates,
-- including Flyway's own history table. The application must not be able to change it.
REVOKE ALL ON TABLE flyway_schema_history FROM "${app_role}";
