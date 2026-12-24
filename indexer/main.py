"""The indexer service: consumes ticket events, and answers the app's embed and compose calls."""
import logging
import os
import time
from contextlib import asynccontextmanager

from fastapi import FastAPI, Response
from pydantic import BaseModel

from consumer import Indexer
from embed import embed
from guard import Guard
from vectors import Vectors

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
logging.getLogger("httpx").setLevel(logging.WARNING)

mode = os.environ.get("DELETION_MODE", "guarded").lower()
disabled = {name.strip() for name in os.environ.get("DISABLED_GUARDS", "").split(",") if name.strip()}
state: dict[str, Indexer] = {}


@asynccontextmanager
async def lifespan(_app: FastAPI):
    vectors = Vectors(os.environ["QDRANT_URL"])
    for attempt in range(60):
        try:
            vectors.ensure_collection()
            break
        except Exception:
            if attempt == 59:
                raise
            time.sleep(0.5)
    guard = Guard(os.environ["GUARD_DSN"], os.environ["GUARD_MASTER_KEY"])
    indexer = Indexer(os.environ["KAFKA_BOOTSTRAP"], vectors, guard, mode == "guarded", disabled)
    indexer.start()
    state["indexer"] = indexer
    yield
    indexer.stop()


app = FastAPI(lifespan=lifespan)


class Text(BaseModel):
    text: str


class Question(BaseModel):
    question: str
    passages: list[str]


@app.get("/health")
def health(response: Response):
    alive = state["indexer"].is_alive()
    response.status_code = 200 if alive else 503
    return {"consuming": alive, "mode": mode, "disabledGuards": sorted(disabled)}


@app.post("/embed")
def embed_text(body: Text):
    return {"vector": embed(body.text)}


@app.post("/compose")
def compose(body: Question):
    # No paid model: the answer is the retrieved passages themselves.
    return {"passages": body.passages}
