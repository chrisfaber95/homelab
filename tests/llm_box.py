"""The database `llm` for the tests of the router and the helper."""
import shared_postgres


def new_database():
    shared_postgres.new_database("llm", ("llm_router", "llm_helper"), shared_postgres.ROOT / "llm" / "sql")


def dsn(role):
    return f"host={shared_postgres.server().root} dbname=llm user={role}"


CLOSED = "host=/nonexistent dbname=llm user=llm_router"  # what a stopped PostgreSQL looks like: no socket
