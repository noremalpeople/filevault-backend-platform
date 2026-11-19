"""Run the genuine DocPilot app with a test-only pause before a checkpointed graph node."""
import os
import sys
import time
from pathlib import Path

import uvicorn
from langgraph.checkpoint.sqlite import SqliteSaver

from app import main
from app.agent import Agent


def gate_file(suffix):
    return Path(os.environ["FILEVAULT_TEST_CHECKPOINT_GATE"]).with_suffix(suffix)


def pause():
    gate_file(".ready").touch()
    release = gate_file(".release")
    until = time.monotonic() + 60
    while not release.is_file():
        if time.monotonic() >= until:
            raise TimeoutError("The native test did not release the checkpoint gate.")
        time.sleep(0.04)


MODE = os.environ.get("FILEVAULT_TEST_CHECKPOINT_MODE", "verify")


class PausedSaver(SqliteSaver):
    def put(self, *args, **kwargs):
        if MODE == "before-write" and gate_file(".armed").is_file():
            pause()
        return super().put(*args, **kwargs)

    def put_writes(self, *args, **kwargs):
        if MODE == "before-write" and gate_file(".armed").is_file():
            pause()
        return super().put_writes(*args, **kwargs)


class PausedAgent(Agent):
    def run(self, request, request_id, feed=None):
        if MODE == "watch":
            gate_file(".invoked").touch()
        turn = super().run(request, request_id, feed)
        if MODE == "after-write" and gate_file(".armed").is_file():
            pause()
        return turn

    def read_document_chunk(self, state):
        if MODE == "verify":
            pause()
        return super().read_document_chunk(state)


if __name__ == "__main__":
    main.Agent = PausedAgent
    main.SqliteSaver = PausedSaver
    app = main.create_app()

    @app.middleware("http")
    async def observe_reattachment(request, call_next):
        response = await call_next(request)
        if request.url.path == "/internal/stream/events" and response.status_code == 200:
            gate_file(".attached").touch()
        return response

    uvicorn.run(app, host="127.0.0.1", port=int(sys.argv[1]), access_log=False)
