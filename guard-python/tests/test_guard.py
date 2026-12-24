import unittest

from pod_guard import CheckedWrite, ConsumerFilter, RestoreGate


class Ledger:
    def __init__(self, *erased):
        self.erased = set(erased)
        self.away = False

    def is_erased(self, subject):
        if self.away:
            raise ConnectionError("away")
        return subject in self.erased

    def everyone(self):
        return sorted(self.erased)


class GuardTest(unittest.TestCase):
    def test_a_write_for_an_erased_user_is_undone(self):
        ledger, store = Ledger(), []

        def late_deletion():
            ledger.erased.add("bob")
            store.append("bob")

        self.assertFalse(CheckedWrite(ledger).write("bob", late_deletion, lambda: store.remove("bob")))
        self.assertEqual([], store)

    def test_a_write_is_undone_if_the_ledger_cannot_answer(self):
        ledger, store = Ledger(), []
        ledger.away = True
        with self.assertRaises(ConnectionError):
            CheckedWrite(ledger).write("cat", lambda: store.append("cat"), lambda: store.remove("cat"))
        self.assertEqual([], store)

    def test_a_replayed_event_removes_and_a_held_user_is_left_alone(self):
        done = []
        events = ConsumerFilter(Ledger("dee", "eve"), held=lambda user: user == "eve")
        for user in ("dee", "eve", "fay"):
            events.handle(user, lambda: done.append("wrote " + user), lambda: done.append("removed " + user))
        self.assertEqual(["removed dee", "wrote fay"], done)

    def test_the_restore_gate_skips_the_held_and_does_nothing_for_none(self):
        removed = []
        RestoreGate(Ledger("gil", "hal"), held=lambda user: user == "hal").apply(removed.append)
        RestoreGate(Ledger()).apply(removed.append)
        self.assertEqual([["gil"]], removed)


if __name__ == "__main__":
    unittest.main()
