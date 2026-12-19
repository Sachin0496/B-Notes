"""B-Notes storage. Only saved meeting notes appear in the session graph."""

from __future__ import annotations

import json
import sqlite3
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Literal
from uuid import uuid4

from backend.errors import ConflictError, GuardBlockedError, NotFoundError
from backend.schemas import (
    ApprovalPacket,
    GuardVerdict,
    ProposedAction,
    utc_now_iso,
)
from backend.verifier.tracer import scrub_text


class SandboxedActionLedger:
    """Store meeting notes and one-time approvals in the existing SQLite ledger."""

    def __init__(self, db_path: str | Path) -> None:
        self._db_path = Path(db_path)
        self._db_path.parent.mkdir(parents=True, exist_ok=True)
        self._init_db()

    @contextmanager
    def _connect(self):
        conn = sqlite3.connect(str(self._db_path), timeout=5.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA foreign_keys = ON;")
        conn.execute("PRAGMA busy_timeout = 5000;")
        try:
            with conn:
                yield conn
        finally:
            conn.close()

    def _init_db(self) -> None:
        with self._connect() as conn:
            conn.execute("PRAGMA journal_mode = WAL;")
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS ledger_entries (
                    entry_id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL,
                    action_id TEXT NOT NULL,
                    action_type TEXT NOT NULL,
                    risk_tier TEXT NOT NULL,
                    target_entity TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    dry_run_diff TEXT NOT NULL,
                    status TEXT NOT NULL,
                    approval_id TEXT,
                    created_at TEXT NOT NULL
                )
                """
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS pending_approvals (
                    approval_id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL,
                    action_json TEXT NOT NULL,
                    evidence_summary TEXT NOT NULL,
                    confidence REAL NOT NULL,
                    reason_flagged TEXT NOT NULL,
                    voice_prompt TEXT NOT NULL,
                    status TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    resolved_at TEXT,
                    resolution_note TEXT
                )
                """
            )
            conn.execute("CREATE INDEX IF NOT EXISTS idx_ledger_session ON ledger_entries(session_id)")
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_approvals_session_status ON pending_approvals(session_id, status)"
            )

    def save(
        self,
        session_id: str,
        action: ProposedAction,
        guard: GuardVerdict,
        evidence_summary: str,
        cautious_mode: bool,
    ) -> tuple[list[dict], list[ApprovalPacket]]:
        if guard.status == "BLOCK" or action.action_type != "save_meeting_note":
            raise GuardBlockedError("Meeting cannot be saved.")
        flags = []
        if cautious_mode:
            flags.append("Cautious mode")
        if guard.status == "WARN":
            flags.append(scrub_text(guard.reason))
        if action.confidence < 0.75 or not action.reversible:
            flags.append("Review required")
        with self._connect() as conn:
            if not flags:
                return [self._insert_ledger_entry(conn, session_id, action, None)], []
            packet = ApprovalPacket(
                session_id=session_id,
                action=action,
                evidence_summary=scrub_text(evidence_summary),
                confidence=action.confidence,
                reason_flagged=", ".join(flags),
            )
            # The original SQLite schema requires a value for this unused prompt column.
            conn.execute(
                """
                INSERT INTO pending_approvals
                (approval_id, session_id, action_json, evidence_summary, confidence, reason_flagged,
                 voice_prompt, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, '', 'PENDING', ?)
            """,
                (
                    packet.approval_id,
                    session_id,
                    action.model_dump_json(),
                    packet.evidence_summary,
                    packet.confidence,
                    packet.reason_flagged,
                    packet.created_at,
                ),
            )
            return [], [packet]

    @staticmethod
    def _insert_ledger_entry(
        conn: sqlite3.Connection,
        session_id: str,
        action: ProposedAction,
        approval_id: str | None,
    ) -> dict[str, Any]:
        entry_id = f"led-{uuid4().hex[:10]}"
        created_at = utc_now_iso()
        payload_json = json.dumps(action.payload, ensure_ascii=False, sort_keys=True)
        diff = action.dry_run_diff
        conn.execute(
            """
            INSERT INTO ledger_entries (
                entry_id, session_id, action_id, action_type, risk_tier,
                target_entity, payload_json, dry_run_diff, status,
                approval_id, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                entry_id,
                session_id,
                action.action_id,
                action.action_type,
                action.risk_tier,
                action.target_entity,
                payload_json,
                diff,
                "EXECUTED",
                approval_id,
                created_at,
            ),
        )
        return {
            "entry_id": entry_id,
            "session_id": session_id,
            "action_id": action.action_id,
            "action_type": action.action_type,
            "risk_tier": action.risk_tier,
            "target_entity": action.target_entity,
            "payload": action.payload,
            "dry_run_diff": diff,
            "status": "EXECUTED",
            "approval_id": approval_id,
            "created_at": created_at,
        }

    def resolve_approval(self, approval_id: str, decision: Literal["APPROVE", "REJECT"]) -> dict:
        with self._connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = conn.execute(
                """
                SELECT * FROM pending_approvals WHERE approval_id = ?
                AND json_extract(action_json, '$.action_type') = 'save_meeting_note'
            """,
                (approval_id,),
            ).fetchone()
            if not row:
                raise NotFoundError("Meeting approval", approval_id)
            if row["status"] != "PENDING":
                raise ConflictError("Meeting approval already resolved.")
            entry = None
            status = "REJECTED"
            if decision == "APPROVE":
                action = ProposedAction.model_validate_json(row["action_json"])
                entry = self._insert_ledger_entry(conn, row["session_id"], action, approval_id)
                status = "APPROVED"
            resolved = utc_now_iso()
            conn.execute(
                """
                UPDATE pending_approvals SET status = ?, resolved_at = ?, resolution_note = ?
                WHERE approval_id = ?
            """,
                (status, resolved, decision, approval_id),
            )
            return {
                "approval_id": approval_id,
                "session_id": row["session_id"],
                "status": status,
                "decision": decision,
                "resolved_at": resolved,
                "resolution_note": decision,
                "ledger_entry": entry,
            }

    def list_pending(self, session_id: str | None = None) -> list[ApprovalPacket]:
        with self._connect() as conn:
            rows = conn.execute(
                """
                SELECT * FROM pending_approvals WHERE status='PENDING'
                AND json_extract(action_json, '$.action_type') = 'save_meeting_note'
                AND (? IS NULL OR session_id=?) ORDER BY created_at
            """,
                (session_id, session_id),
            )
            return [
                ApprovalPacket(**dict(row), action=ProposedAction.model_validate_json(row["action_json"]))
                for row in rows
            ]

    def list_ledger(self, session_id: str | None = None, limit: int = 50) -> list[dict]:
        with self._connect() as conn:
            rows = conn.execute(
                """
                SELECT * FROM ledger_entries WHERE action_type='save_meeting_note'
                AND (? IS NULL OR session_id=?) ORDER BY created_at DESC LIMIT ?
            """,
                (session_id, session_id, limit),
            )
            entries = []
            for row in rows:
                entry = dict(row)
                entry["payload"] = json.loads(entry.pop("payload_json"))
                entries.append(entry)
            return entries

    def snapshot(self, session_id: str | None = None) -> dict:
        """Project saved versions from the ledger, so rejected drafts never create graph nodes."""
        nodes, edges = [], []
        latest = {}
        for entry in self.list_ledger(session_id, limit=-1):
            key, note_id = entry["session_id"], entry["entry_id"]
            if key not in latest:
                nodes.append({"node_id": "session-" + key, "node_type": "Session", "label": key})
            payload = entry["payload"]
            nodes.append(
                {
                    "node_id": note_id,
                    "node_type": "ActionRecord",
                    "label": entry["dry_run_diff"],
                    "properties": {
                        "decisions": payload["decisions"],
                        "action_items": payload["action_items"],
                    },
                }
            )
            edges.append(
                {
                    "edge_id": entry["action_id"],
                    "source_node": "session-" + key,
                    "target_node": note_id,
                    "relation": "RECORDED_MEETING",
                    "source": "user_utterance",
                    "timestamp": entry["created_at"],
                    "status": "superseded" if key in latest else "active",
                    "superseded_by": latest.get(key),
                }
            )
            latest[key] = entry["action_id"]
        return {"session_id": session_id, "nodes": nodes, "edges": edges}
