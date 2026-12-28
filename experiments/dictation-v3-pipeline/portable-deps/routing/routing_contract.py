"""Research-only routing contract; no audio, models, identity or deletion."""

from dataclasses import dataclass
from enum import Enum
import re
from typing import Optional


class State(str, Enum):
    CONFIDENT = "confident"
    UNCERTAIN = "uncertain"
    OVERLAP = "overlap"


@dataclass(frozen=True)
class Chunk:
    session: str
    chunk_id: str
    revision: int
    start_ms: int
    end_ms: int
    text: str
    state: State
    group: Optional[int] = None
    final: bool = False


@dataclass(frozen=True)
class Routed:
    chunk: Chunk
    line: str
    review: bool


class SessionRouter:
    """Stable IDs for one current session only, never a speaker identity.

    Accepted source intervals and text are unchanged. Overlap is expected:
    overlapping intervals may exist in independent chunks. A later revision
    supersedes a composing display only, preserving the previous revision.
    """

    hard_exclude_enabled = False
    _safe_id = re.compile(r"[A-Za-z0-9_-]{1,64}\Z")

    def __init__(self, session: str):
        if not self._safe_id.fullmatch(session):
            raise ValueError("invalid session token")
        self.session = session
        self._groups = {}
        self._latest = {}
        self._history = {}
        self._closed = False

    def register(self, session: str, group: int):
        if self._closed or session != self.session:
            raise ValueError("not current session")
        if type(group) is not int or group < 0:
            raise ValueError("invalid anonymous group")
        if group not in self._groups:
            self._groups[group] = f"화자 {len(self._groups) + 1}"
        return self._groups[group]

    def ingest(self, chunk: Chunk):
        if self._closed or chunk.session != self.session:
            raise ValueError("not current session")
        if not self._safe_id.fullmatch(chunk.chunk_id):
            raise ValueError("invalid chunk token")
        if (type(chunk.revision) is not int or chunk.revision < 0
                or type(chunk.start_ms) is not int or type(chunk.end_ms) is not int
                or chunk.start_ms < 0 or chunk.end_ms <= chunk.start_ms
                or not isinstance(chunk.state, State) or not isinstance(chunk.text, str)
                or type(chunk.final) is not bool
                or (chunk.group is not None and
                    (type(chunk.group) is not int or chunk.group < 0))):
            raise ValueError("invalid chunk fields")
        versions = self._history.get(chunk.chunk_id, {})
        if chunk.revision in versions:
            if versions[chunk.revision].chunk != chunk:
                raise ValueError("conflicting revision")
            return versions[chunk.revision]
        previous = self._latest.get(chunk.chunk_id)
        if previous:
            old = previous.chunk
            if (chunk.start_ms, chunk.end_ms) != (old.start_ms, old.end_ms):
                raise ValueError("source interval cannot be changed")
            if chunk.revision < old.revision:
                raise ValueError("stale revision")
            if old.final:
                raise ValueError("final chunk is immutable; corrections use separate records")
        # Unregistered, uncertain and overlap evidence all stay visible.
        confident = chunk.state is State.CONFIDENT and chunk.group in self._groups
        routed = Routed(chunk, self._groups[chunk.group] if confident else "익명", not confident)
        self._history.setdefault(chunk.chunk_id, {})[chunk.revision] = routed
        self._latest[chunk.chunk_id] = routed
        return routed

    def timeline(self):
        if self._closed:
            raise ValueError("session closed")
        return tuple(sorted(self._latest.values(),
                            key=lambda r: (r.chunk.start_ms, r.chunk.end_ms, r.chunk.chunk_id)))

    def history(self, chunk_id):
        if self._closed:
            raise ValueError("session closed")
        return tuple(v for _, v in sorted(self._history.get(chunk_id, {}).items()))

    def close(self):
        """Discard transient routing references; caller owns source data."""
        self._closed = True
        self._groups.clear()
        self._latest.clear()
        self._history.clear()
