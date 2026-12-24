"""Reads ticket events and writes their embeddings. An offset is committed only after the event is fully dealt
with, so a crash causes a retry."""
import json
import logging
import threading

from confluent_kafka import Consumer, KafkaError, TopicPartition

from embed import embed

log = logging.getLogger("indexer")


class Indexer(threading.Thread):
    def __init__(self, bootstrap, vectors, guard, guarded: bool, disabled: set[str]):
        super().__init__(name="consumer", daemon=True)
        self._vectors = vectors
        self._guard = guard
        self._guarded = guarded
        self._filter = guarded and "ledger-filter" not in disabled
        self._check_after_write = guarded and "write-then-check" not in disabled
        self._stopping = threading.Event()
        self._consumer = Consumer({
            "bootstrap.servers": bootstrap,
            "group.id": "indexer",
            "enable.auto.commit": False,
            "auto.offset.reset": "earliest",
            "session.timeout.ms": 45000,
            "topic.metadata.refresh.interval.ms": 2000,
        })

    def stop(self):
        self._stopping.set()
        self.join(timeout=10)

    def run(self):
        self._consumer.subscribe(["tickets"])
        failures = 0
        try:
            while not self._stopping.is_set():
                message = self._consumer.poll(0.2)
                if message is None:
                    continue
                if message.error():
                    if message.error().code() != KafkaError._PARTITION_EOF:
                        log.warning("Kafka: %s", message.error())
                    continue
                try:
                    self._handle(json.loads(message.value()))
                    self._consumer.commit(message=message, asynchronous=False)
                    failures = 0
                except Exception as error:  # an outage is not a bad message: try the same one again
                    failures += 1
                    log.warning("Event at %s:%s failed, will retry: %s", message.partition(), message.offset(), error)
                    self._rewind(message)
                    self._stopping.wait(min(0.2 * 2 ** min(failures, 5), 3))
        finally:
            self._consumer.close()  # leaves the group at once, so its offsets can be reset

    def _rewind(self, message):
        try:
            self._consumer.seek(TopicPartition(message.topic(), message.partition(), message.offset()))
        except Exception as error:  # the partition was taken away; its new owner starts from the last commit
            log.warning("Could not rewind: %s", error)

    def _handle(self, event):
        user_id = event["userId"]
        if self._filter and self._guard.is_erased(user_id):
            self._vectors.delete_user(user_id)  # an earlier attempt may have written before it crashed
            return
        if "sealed" in event:
            content = self._guard.open(user_id, event["sealed"])
            if content is None:
                self._vectors.delete_user(user_id)
                return
            data = json.loads(content)
        else:
            data = event["data"]
        text = data["subject"] + "\n" + data["body"]
        self._vectors.upsert(event["ticketId"], user_id, text, embed(text))
        # Write, then check: the deletion can land between a check and the write that follows it.
        if self._check_after_write and self._guard.is_erased(user_id):
            self._vectors.delete_user(user_id)
