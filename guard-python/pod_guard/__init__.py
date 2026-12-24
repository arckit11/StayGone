"""Stops late writes and replays from restoring erased users: the ledger, the checked write, the consumer filter
and the restore gate. The Java library in guard-java does the same, against the same table.

IDs are passed as text and compared as whatever type the column is, so a uuid or bigint column works too.
"""
import threading

__all__ = ["DeletionLedger", "CheckedWrite", "ConsumerFilter", "RestoreGate"]

SCHEMA = (
    """CREATE TABLE IF NOT EXISTS deletion_ledger (
           subject_id text PRIMARY KEY,
           erased_at  timestamptz NOT NULL DEFAULT now(),
           details    jsonb
       )""",
    "CREATE INDEX IF NOT EXISTS deletion_ledger_erased ON deletion_ledger (erased_at)",
)


def _nobody(_subject: str) -> bool:
    return False


class DeletionLedger:
    """The IDs of erased users. It holds no name, email or other value.

    Keep it in a PostgreSQL database of its own: a ledger restored along with the app's database forgets exactly the
    deletions that the restore brings back. A failure to reach it is raised; treat the user as possibly erased.
    Safe to share between threads.
    """

    def __init__(self, dsn: str):
        self._dsn = dsn
        self._connection = None
        self._lock = threading.Lock()

    def _run(self, sql: str, params: tuple = ()) -> list:
        import psycopg  # here, so that the rest can be used and tested without it

        with self._lock:
            try:
                if self._connection is None or self._connection.closed:
                    self._connection = psycopg.connect(self._dsn, autocommit=True)
                cursor = self._connection.execute(sql, params)
                return cursor.fetchall() if cursor.description else []
            except psycopg.OperationalError:
                self._connection = None
                raise

    def create_table(self) -> None:
        """Creates the table if there is none. Use your own migrations instead if you have them."""
        for sql in SCHEMA:
            self._run(sql)

    def record(self, subject: str, details: str | None = None) -> None:
        """Record a user before removing their data, so that no write can slip in behind the removal."""
        self._run("INSERT INTO deletion_ledger (subject_id, details) VALUES (%s, %s) ON CONFLICT DO NOTHING",
                  (subject, details))

    def is_erased(self, subject: str) -> bool:
        return bool(self._run("SELECT 1 FROM deletion_ledger WHERE subject_id = %s", (subject,)))

    def everyone(self) -> list[str]:
        return [row[0] for row in self._run("SELECT subject_id::text FROM deletion_ledger")]


class CheckedWrite:
    """Write, then check. Asking before a write is not enough, because a deletion can land between the question and
    the write. If the ledger cannot answer, the write is undone and the failure passed on."""

    def __init__(self, ledger, held=_nobody):
        self._ledger = ledger
        self._held = held

    def write(self, subject: str, write, undo) -> bool:
        """False if the user has been erased, and the write was undone."""
        write()
        try:
            erased = self._ledger.is_erased(subject) and not self._held(subject)
        except Exception:
            undo()
            raise
        if erased:
            undo()
        return not erased


class ConsumerFilter:
    """For whatever copies events into another store, so that a delayed, replayed or retried event does not put an
    erased user back. Commit the event only after handle returns; a failure then means it comes again.

    held: users under a legal hold, whose remaining data is neither added to nor removed. The two switches are for
    showing that a test notices when one is off.
    """

    def __init__(self, ledger, held=_nobody, filter_erased: bool = True, check_after_write: bool = True):
        self._ledger = ledger
        self._held = held
        self._checked = CheckedWrite(ledger, held)
        self.filter_erased = filter_erased
        self.check_after_write = check_after_write

    def handle(self, subject: str, apply, remove) -> None:
        """apply() writes what the event says. remove() removes all this consumer holds of the user, and must be
        safe to run when there is nothing."""
        if self._held(subject) and self._ledger.is_erased(subject):
            return
        if self.filter_erased and self._ledger.is_erased(subject):
            remove()  # an earlier attempt may have written before it failed
            return
        if self.check_after_write:
            self._checked.write(subject, apply, remove)
        else:
            apply()


class RestoreGate:
    """A backup taken before a deletion still holds the user. Run this after a restore and before the database takes
    traffic. Running it on every start is simplest, since an app cannot tell from inside whether it was restored."""

    def __init__(self, ledger, held=_nobody):
        self._ledger = ledger
        self._held = held

    def apply(self, remove) -> None:
        """remove(ids) removes these users' data from the restored database; it is not called for none."""
        erased = [subject for subject in self._ledger.everyone() if not self._held(subject)]
        if erased:
            remove(erased)
