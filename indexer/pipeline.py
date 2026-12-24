"""What happens to one ticket event, wherever it comes from: the topic, or the dead-letter table."""
import json

from pod_guard import ConsumerFilter

from embed import embed


class Pipeline:
    def __init__(self, stores, guard, guarded: bool, disabled: set[str]):
        self.stores = stores
        self.guard = guard
        self.filter = guarded and "ledger-filter" not in disabled
        self.check_after_write = guarded and "write-then-check" not in disabled
        # A held user's remaining data is neither added to nor removed.
        self._events = ConsumerFilter(guard.ledger, held=guard.is_held if guarded else lambda _user: False,
                                      filter_erased=self.filter, check_after_write=self.check_after_write)

    def handle(self, event: dict):
        user_id = event["userId"]
        self._events.handle(user_id, lambda: self._write(event), lambda: self.stores.delete_user(user_id))

    def _write(self, event: dict):
        user_id = event["userId"]
        if "sealed" in event:
            content = self.guard.open(user_id, event["sealed"])
            if content is None:  # the key is gone, so the user is
                self.stores.delete_user(user_id)
                return
            data = json.loads(content)
        else:
            data = event["data"]
        text = data["subject"] + "\n" + data["body"]
        self.stores.upsert(event["ticketId"], user_id, text, embed(text))

    def remove_if_erased(self, user_id: str):
        if self.guard.is_erased(user_id) and not self.guard.is_held(user_id):
            self.stores.delete_user(user_id)
