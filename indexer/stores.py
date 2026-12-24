"""The places the indexer copies ticket text into. Each can write one ticket and remove one user's copies.

Every write is keyed by the ticket ID, so a redelivered event overwrites rather than duplicates.
"""
import os

import httpx
import psycopg

from embed import SIZE

LIMIT = 3.0  # seconds: every outside call gets a time limit


class Qdrant:
    name = "qdrant"
    PREFIX = "tickets"

    def __init__(self):
        self._http = httpx.Client(base_url=os.environ["QDRANT_URL"], timeout=LIMIT)

    def ensure(self, collection: str = PREFIX):
        if self._http.get("/collections/" + collection).status_code == 404:
            response = self._http.put("/collections/" + collection,
                                      json={"vectors": {"size": SIZE, "distance": "Cosine"}})
            if response.status_code != 409:  # created in the meantime
                response.raise_for_status()

    def upsert(self, ticket_id, user_id, text, vector, collection: str = PREFIX):
        self.upsert_points([{"id": ticket_id, "vector": vector,
                             "payload": {"user_id": user_id, "ticket_id": ticket_id, "text": text}}], collection)

    def upsert_points(self, points, collection: str = PREFIX):
        self._http.put(f"/collections/{collection}/points?wait=true", json={"points": points}).raise_for_status()

    def read_all(self):
        points, offset = [], None
        while True:
            body = {"limit": 1000, "with_payload": True}
            if offset is not None:
                body["offset"] = offset
            response = self._http.post(f"/collections/{self.PREFIX}/points/scroll", json=body)
            response.raise_for_status()
            result = response.json()["result"]
            points += result["points"]
            offset = result.get("next_page_offset")
            if offset is None:
                return points

    def delete_user(self, user_id):
        """From every copy of the collection, including one a migration is filling."""
        response = self._http.get("/collections")
        response.raise_for_status()
        matching = {"must": [{"key": "user_id", "match": {"value": user_id}}]}
        for collection in response.json()["result"]["collections"]:
            if collection["name"].startswith(self.PREFIX):
                self._http.post(f"/collections/{collection['name']}/points/delete?wait=true",
                                json={"filter": matching}).raise_for_status()


class PgVector:
    name = "pgvector"

    def __init__(self):
        self._dsn = os.environ["APP_DSN"]
        self._connection = None

    def _run(self, sql, params):
        try:
            if self._connection is None or self._connection.closed:
                self._connection = psycopg.connect(self._dsn, autocommit=True)
            self._connection.execute(sql, params)
        except psycopg.OperationalError:
            self._connection = None
            raise

    def ensure(self):
        pass  # the app's migrations create the table

    def upsert(self, ticket_id, user_id, text, vector):
        self._run("""INSERT INTO ticket_embedding (point_id, user_id, content, embedding)
                     VALUES (%s, %s, %s, %s::vector)
                     ON CONFLICT (point_id) DO UPDATE SET content = excluded.content, embedding = excluded.embedding""",
                  (ticket_id, user_id, text, str(vector)))

    def delete_user(self, user_id):
        self._run("DELETE FROM ticket_embedding WHERE user_id = %s", (user_id,))


class MongoDb:
    name = "mongodb"

    def __init__(self):
        from pymongo import MongoClient
        client = MongoClient(os.environ["MONGO_URL"], serverSelectionTimeoutMS=3000, socketTimeoutMS=3000)
        self._history = client["support"]["ticket_history"]

    def ensure(self):
        self._history.create_index("user_id")

    def upsert(self, ticket_id, user_id, text, vector):
        self._history.replace_one({"_id": ticket_id}, {"_id": ticket_id, "user_id": user_id, "text": text},
                                  upsert=True)

    def delete_user(self, user_id):
        self._history.delete_many({"user_id": user_id})


class Elasticsearch:
    name = "elasticsearch"
    INDEX = "/tickets"

    def __init__(self):
        self._http = httpx.Client(base_url=os.environ["ELASTICSEARCH_URL"], timeout=LIMIT)

    def ensure(self):
        if self._http.head(self.INDEX).status_code == 404:
            mapping = {"settings": {"number_of_replicas": 0},
                       "mappings": {"properties": {"user_id": {"type": "keyword"}, "text": {"type": "text"}}}}
            response = self._http.put(self.INDEX, json=mapping, timeout=30)
            if response.status_code != 400:  # created in the meantime
                response.raise_for_status()

    def upsert(self, ticket_id, user_id, text, vector):
        self._http.put(f"{self.INDEX}/_doc/{ticket_id}",
                       json={"user_id": user_id, "text": text}).raise_for_status()

    def delete_user(self, user_id):
        # A search cannot see a document until a refresh, so neither can delete-by-query.
        self._http.post(self.INDEX + "/_refresh").raise_for_status()
        self._http.post(self.INDEX + "/_delete_by_query?refresh=true&conflicts=proceed",
                        json={"query": {"term": {"user_id": user_id}}}).raise_for_status()


class S3:
    name = "s3"
    BUCKET = "tickets"

    def __init__(self):
        import boto3
        from botocore.config import Config
        self._s3 = boto3.client(
            "s3", endpoint_url=os.environ["S3_URL"], region_name="us-east-1",
            aws_access_key_id="pod", aws_secret_access_key="pod-secret",
            config=Config(connect_timeout=LIMIT, read_timeout=LIMIT, retries={"total_max_attempts": 1},
                          s3={"addressing_style": "path"},
                          request_checksum_calculation="when_required"))

    def ensure(self):
        if self.BUCKET not in [bucket["Name"] for bucket in self._s3.list_buckets()["Buckets"]]:
            self._s3.create_bucket(Bucket=self.BUCKET)

    def upsert(self, ticket_id, user_id, text, vector):
        self._s3.put_object(Bucket=self.BUCKET, Key=f"users/{user_id}/{ticket_id}.txt", Body=text.encode())

    def delete_user(self, user_id):
        pages = self._s3.get_paginator("list_objects_v2").paginate(Bucket=self.BUCKET, Prefix=f"users/{user_id}/")
        for page in pages:
            for found in page.get("Contents", []):
                self._s3.delete_object(Bucket=self.BUCKET, Key=found["Key"])


class Chroma:
    name = "chroma"
    COLLECTIONS = "/api/v2/tenants/default_tenant/databases/default_database/collections"

    def __init__(self):
        self._http = httpx.Client(base_url=os.environ["CHROMA_URL"], timeout=LIMIT)
        self._id = None

    def ensure(self):
        response = self._http.post(self.COLLECTIONS, json={"name": "tickets", "get_or_create": True}, timeout=30)
        response.raise_for_status()
        self._id = response.json()["id"]

    def upsert(self, ticket_id, user_id, text, vector):
        self._call("upsert", {"ids": [ticket_id], "embeddings": [vector], "documents": [text],
                              "metadatas": [{"user_id": user_id}]})

    def delete_user(self, user_id):
        self._call("delete", {"where": {"user_id": user_id}})

    def _call(self, action, body):
        if self._id is None:
            self.ensure()
        response = self._http.post(f"{self.COLLECTIONS}/{self._id}/{action}", json=body)
        if response.status_code == 404:  # the collection was made again since we last looked
            self.ensure()
            response = self._http.post(f"{self.COLLECTIONS}/{self._id}/{action}", json=body)
        response.raise_for_status()


class Stores:
    """Qdrant always, and whichever of the others STORES names."""

    OPTIONAL = {store.name: store for store in (PgVector, Elasticsearch, MongoDb, S3, Chroma)}

    def __init__(self, names: str):
        chosen = {name.strip() for name in names.split(",") if name.strip()}
        self.qdrant = Qdrant()
        self.all = [self.qdrant] + [make() for name, make in self.OPTIONAL.items() if name in chosen]

    def ensure(self):
        for store in self.all:
            store.ensure()

    def upsert(self, ticket_id, user_id, text, vector):
        for store in self.all:
            store.upsert(ticket_id, user_id, text, vector)

    def delete_user(self, user_id):
        for store in self.all:
            store.delete_user(user_id)
