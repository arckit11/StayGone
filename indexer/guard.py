"""The consumer's side of the guard: the library's deletion ledger, plus this app's legal holds and sealed events.

The layout of wrapped keys and sealed payloads is that of SubjectKeys.java: 12-byte IV, then AES-GCM ciphertext
and tag, with the user ID as additional authenticated data.
"""
import base64

import psycopg
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from pod_guard import DeletionLedger


class Guard:
    def __init__(self, dsn: str, master_key: str):
        self._dsn = dsn
        self._master = AESGCM(base64.b64decode(master_key))
        self._connection = None
        self.ledger = DeletionLedger(dsn)

    def _one(self, sql: str, *params):
        try:
            if self._connection is None or self._connection.closed:
                self._connection = psycopg.connect(self._dsn, autocommit=True)
            return self._connection.execute(sql, params).fetchone()
        except psycopg.OperationalError:
            self._connection = None
            raise

    def is_erased(self, user_id: str) -> bool:
        return self.ledger.is_erased(user_id)

    def is_held(self, user_id: str) -> bool:
        return self._one("""SELECT 1 FROM legal_hold
                             WHERE subject_id = %s AND (expires_at IS NULL OR expires_at > now())""",
                         user_id) is not None

    def open(self, user_id: str, sealed: str) -> str | None:
        """The plaintext, or None if the user's key has been destroyed."""
        row = self._one("SELECT wrapped_key FROM subject_key WHERE subject_id = %s", user_id)
        if row is None or row[0] is None:
            return None
        aad = user_id.encode()
        key = self._decrypt(self._master, bytes(row[0]), aad)
        return self._decrypt(AESGCM(key), base64.b64decode(sealed), aad).decode()

    @staticmethod
    def _decrypt(cipher: AESGCM, data: bytes, aad: bytes) -> bytes:
        return cipher.decrypt(data[:12], data[12:], aad)
