"""A small helper class for opening PostgreSQL connections."""

import os
from contextlib import contextmanager

import psycopg
from psycopg.rows import dict_row


class Database:
    """Creates a database connection when the app needs one."""

    def __init__(self, connection_string=None):
        self.connection_string = connection_string or os.getenv("DATABASE_URL")
        if not self.connection_string:
            raise ValueError("DATABASE_URL is missing. Check backend/.env.")

    @contextmanager
    def connection(self):
        """Commit successful work and roll back work that raises an error."""
        connection = psycopg.connect(self.connection_string, row_factory=dict_row)
        try:
            with connection:
                yield connection
        finally:
            connection.close()
