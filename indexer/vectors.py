import httpx

from embed import SIZE

COLLECTION = "/collections/tickets"


class Vectors:
    def __init__(self, url: str):
        self._http = httpx.Client(base_url=url, timeout=3.0)

    def ensure_collection(self):
        if self._http.get(COLLECTION).status_code == 404:
            response = self._http.put(COLLECTION, json={"vectors": {"size": SIZE, "distance": "Cosine"}})
            if response.status_code != 409:  # created in the meantime
                response.raise_for_status()

    def upsert(self, ticket_id: str, user_id: str, text: str, vector: list[float]):
        # The point ID is the ticket ID, so a redelivered event overwrites rather than duplicates.
        point = {"id": ticket_id, "vector": vector,
                 "payload": {"user_id": user_id, "ticket_id": ticket_id, "text": text}}
        self._http.put(COLLECTION + "/points?wait=true", json={"points": [point]}).raise_for_status()

    def delete_user(self, user_id: str):
        matching = {"must": [{"key": "user_id", "match": {"value": user_id}}]}
        self._http.post(COLLECTION + "/points/delete?wait=true", json={"filter": matching}).raise_for_status()
