"""The indexer service: consumes ticket events, copies them into the stores, and answers the app's model calls."""
import logging
import os
import time
from contextlib import asynccontextmanager
from datetime import datetime, timedelta, timezone

from fastapi import FastAPI, HTTPException, Response
from pydantic import BaseModel

from consumer import Indexer
from deadletters import DeadLetters
from embed import embed, embed_many, model
from guard import Guard
from migration import Migration
from pipeline import Pipeline
from stores import Stores

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
logging.getLogger("httpx").setLevel(logging.WARNING)

mode = os.environ.get("DELETION_MODE", "guarded").lower()
disabled = {name.strip() for name in os.environ.get("DISABLED_GUARDS", "").split(",") if name.strip()}
test_hooks = os.environ.get("TEST_HOOKS", "false") == "true"
state: dict = {}


@asynccontextmanager
async def lifespan(_app: FastAPI):
    model()  # loaded now, so that the first ticket does not wait for it
    stores = Stores(os.environ.get("STORES", ""))
    for attempt in range(120):
        try:
            stores.ensure()
            break
        except Exception:
            if attempt == 119:
                raise
            time.sleep(0.5)
    guard = Guard(os.environ["GUARD_DSN"], os.environ["GUARD_MASTER_KEY"])
    pipeline = Pipeline(stores, guard, mode == "guarded", disabled)
    dead_letters = DeadLetters(os.environ["APP_DSN"])
    indexer = Indexer(os.environ["KAFKA_BOOTSTRAP"], pipeline, dead_letters)
    indexer.start()
    state.update(indexer=indexer, pipeline=pipeline, dead_letters=dead_letters, migration=Migration(pipeline))
    yield
    indexer.stop()


app = FastAPI(lifespan=lifespan)


class Text(BaseModel):
    text: str


class Texts(BaseModel):
    texts: list[str]


class Question(BaseModel):
    question: str
    passages: list[str]


class Clock(BaseModel):
    hoursAhead: int


@app.get("/health")
def health(response: Response):
    alive = state["indexer"].is_alive()
    response.status_code = 200 if alive else 503
    return {"consuming": alive, "mode": mode, "disabledGuards": sorted(disabled),
            "stores": [store.name for store in state["pipeline"].stores.all]}


@app.post("/embed")
def embed_text(body: Text):
    return {"vector": embed(body.text)}


@app.post("/embed-batch")
def embed_texts(body: Texts):
    return {"vectors": embed_many(body.texts)}


@app.post("/compose")
def compose(body: Question):
    # No paid model: the answer is the retrieved passages themselves.
    return {"passages": body.passages}


def _test_only():
    if not test_hooks:
        raise HTTPException(404)


@app.post("/dead-letters/retry")
def retry_dead_letters(clock: Clock):
    """A simulated clock: run whatever will be due this many hours from now."""
    _test_only()
    later = datetime.now(timezone.utc) + timedelta(hours=clock.hoursAhead)
    return state["dead_letters"].retry_due(state["pipeline"], later)


@app.post("/migrate", status_code=202)
def migrate():
    _test_only()
    state["migration"].start()
    return state["migration"].status


@app.get("/migrate")
def migration_status():
    _test_only()
    return state["migration"].status
