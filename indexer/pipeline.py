"""What happens to one ticket event, wherever it comes from: the topic, or the dead-letter table."""
import json

from embed import embed


class Pipeline:
    def __init__(self, stores, guard, guarded: bool, disabled: set[str]):
        self.stores = stores
        self.guard = guard
        self.guarded = guarded
        self.filter = guarded and "ledger-filter" not in disabled
        self.check_after_write = guarded and "write-then-check" not in disabled

    def handle(self, event: dict):
        user_id = event["userId"]
        erased = self.filter and self.guard.is_erased(user_id)
        if self.guarded and self.guard.is_held(user_id) and self.guard.is_erased(user_id):
            return  # a held user's remaining data is neither added to nor removed
        if erased:
            self.stores.delete_user(user_id)  # an earlier attempt may have written before it crashed
            return
        if "sealed" in event:
            content = self.guard.open(user_id, event["sealed"])
            if content is None:
                self.stores.delete_user(user_id)
                return
            data = json.loads(content)
        else:
            data = event["data"]
        text = data["subject"] + "\n" + data["body"]
        self.stores.upsert(event["ticketId"], user_id, text, embed(text))
        # Write, then check: the deletion can land between a check and the write that follows it.
        if self.check_after_write:
            self.remove_if_erased(user_id)

    def remove_if_erased(self, user_id: str):
        if self.guard.is_erased(user_id) and not self.guard.is_held(user_id):
            self.stores.delete_user(user_id)
