"""Events set aside after repeated failures, kept in the app's database and tried again a day later."""
import json
import logging
from datetime import datetime, timedelta, timezone

import psycopg

log = logging.getLogger("indexer")

DELAY = timedelta(hours=24)


class DeadLetters:
    def __init__(self, dsn: str):
        self._dsn = dsn

    def _connect(self):
        return psycopg.connect(self._dsn, autocommit=True)

    def add(self, user_id: str, payload: str, error: str):
        now = datetime.now(timezone.utc)
        with self._connect() as connection:
            connection.execute(
                """INSERT INTO dead_letter (user_id, payload, error, failed_at, retry_after)
                   VALUES (%s, %s, %s, %s, %s)""", (user_id, payload, error[:500], now, now + DELAY))

    def retry_due(self, pipeline, clock: datetime) -> dict:
        """Processes what would be due at the given time, which a test may set in the future."""
        with self._connect() as connection:
            due = connection.execute("SELECT id, payload FROM dead_letter WHERE retry_after <= %s ORDER BY id",
                                     (clock,)).fetchall()
        done = failed = 0
        for row_id, payload in due:
            try:
                pipeline.handle(json.loads(payload))
            except Exception as error:
                log.warning("Dead letter %s failed again: %s", row_id, error)
                failed += 1
                continue
            with self._connect() as connection:
                connection.execute("DELETE FROM dead_letter WHERE id = %s", (row_id,))
            done += 1
        return {"retried": done, "failed": failed}
