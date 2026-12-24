"""Copies every embedding into the collection for a new model, as an app does when it changes embedding models.

The copy reads first and writes after the vectors have been computed, so anything erased in between is still in
its hands. In guarded mode it is one more writer: it filters against the ledger, writes, then checks again.
"""
import logging
import os
import threading

import httpx

log = logging.getLogger("indexer")

TARGET = "tickets_v2"


class Migration:
    def __init__(self, pipeline):
        self._pipeline = pipeline
        self._model = os.environ["MODEL_URL"]
        self.status = {"state": "idle", "read": 0, "written": 0, "error": None}

    def start(self):
        self.status = {"state": "reading", "read": 0, "written": 0, "error": None}
        threading.Thread(target=self._run, name="migration", daemon=True).start()

    def _run(self):
        try:
            qdrant = self._pipeline.stores.qdrant
            qdrant.ensure(TARGET)
            points = qdrant.read_all()
            self.status.update(state="embedding", read=len(points))
            # The new model is a service of its own, reached like any other.
            response = httpx.post(self._model + "/embed-batch", timeout=60,
                                  json={"texts": [point["payload"]["text"] for point in points]})
            response.raise_for_status()
            copies = [{"id": point["id"], "vector": vector, "payload": point["payload"]}
                      for point, vector in zip(points, response.json()["vectors"])]
            users = {point["payload"]["user_id"] for point in points}
            if self._pipeline.filter:
                erased = {user for user in users if self._pipeline.guard.is_erased(user)}
                copies = [copy for copy in copies if copy["payload"]["user_id"] not in erased]
            self.status["state"] = "writing"
            if copies:
                qdrant.upsert_points(copies, TARGET)
            if self._pipeline.check_after_write:
                for user in users:
                    self._pipeline.remove_if_erased(user)
            self.status.update(state="done", written=len(copies))
        except Exception as error:
            log.exception("The migration failed")
            self.status.update(state="failed", error=str(error))
