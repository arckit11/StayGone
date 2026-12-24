"""Reads ticket events and hands them to the pipeline. An offset is committed only after the event is fully dealt
with, so a crash causes a retry. An event that keeps failing is put aside in a dead-letter table."""
import json
import logging
import threading

from confluent_kafka import Consumer, KafkaError, TopicPartition

log = logging.getLogger("indexer")

ATTEMPTS = 3


class Indexer(threading.Thread):
    def __init__(self, bootstrap, pipeline, dead_letters):
        super().__init__(name="consumer", daemon=True)
        self._pipeline = pipeline
        self._dead_letters = dead_letters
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
                    event = json.loads(message.value())
                    try:
                        self._pipeline.handle(event)
                    except Exception as error:
                        if failures + 1 < ATTEMPTS:
                            raise
                        log.warning("Event at %s:%s failed %d times, setting it aside: %s",
                                    message.partition(), message.offset(), ATTEMPTS, error)
                        self._dead_letters.add(event["userId"], message.value().decode(), str(error))
                    self._consumer.commit(message=message, asynchronous=False)
                    failures = 0
                except Exception as error:  # could not handle it, nor set it aside: try the same one again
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
