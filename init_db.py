"""Create the demo tables and sample data in PostgreSQL."""

from pathlib import Path

from dotenv import load_dotenv

from database import Database


load_dotenv(Path(__file__).with_name(".env"))


def main():
    database = Database()
    schema = Path(__file__).with_name("schema.sql").read_text(encoding="utf-8")
    with database.connection() as connection:
        connection.execute(schema)
    print("Database is ready. Sample doctors and appointments were added.")


if __name__ == "__main__":
    main()
