"""Transcript checks, samples and local English/Hinglish meeting extraction."""

import re

from backend.schemas import EdgeFilterResult, ProposedAction, TurnRequest

_SAMPLES = [
    (
        "meeting_offline_hinglish",
        "Hinglish standup",
        (
            "Team standup: theek hai. We agreed to freeze the API today. "
            "Arjun kal tak testing complete karega aur Priya Monday ko report share karegi."
        ),
    ),
    (
        "meeting_launch",
        "Launch review",
        (
            "We decided to launch on Tuesday. Ravi will send the checklist by Friday. "
            "Priya will confirm the budget by Monday."
        ),
    ),
    (
        "meeting_followups",
        "Open follow-ups",
        "We approved the new design. Someone should schedule a review. Anita will write the release notes.",
    ),
]


def get_demo_scenarios() -> list[dict]:
    return [
        {
            "id": key,
            "title": title,
            "domain_pack": "meeting_notes",
            "transcript": transcript,
            "hardware_state": {"offline_mode": True},
            "source_mode": "replay",
        }
        for key, title, transcript in _SAMPLES
    ]


def check_transcript(request: TurnRequest) -> EdgeFilterResult:
    hw = request.hardware_state
    text = " ".join(request.transcript.split())
    reason = "ok"
    if not hw.hinge_open:
        reason = "hinge_closed"
    elif hw.thermal_c > 45:
        reason = "thermal_throttled"
    elif hw.battery_pct < 5:
        reason = "battery_critical"
    elif not text:
        reason = "missing_transcript"
    hinglish = re.search(r"[\u0900-\u097f]|\b(kal|aaj|karega|karegi|hai|bhej|aur|tak)\b", text, re.IGNORECASE)
    return EdgeFilterResult(
        normalized_transcript=text,
        detected_language="hinglish" if hinglish else "en",
        should_short_circuit=reason != "ok",
        reason=reason,
    )


_DAYS = r"monday|tuesday|wednesday|thursday|friday|saturday|sunday"
_DUE_RE = re.compile(
    rf"\b(?:by|due|before)\s+(tomorrow|today|{_DAYS}|eod|\d{{1,2}}\s+[a-z]{{3,9}}|\d{{1,2}}(?::\d{{2}})?\s*[ap]m)\b"
    rf"|\b((?:kal|aaj)\s+tak|(?:{_DAYS})\s+(?:ko|tak))\b",
    re.IGNORECASE,
)
_DECISION_RE = re.compile(
    r"\b(?:decision(?=:)|decided|agreed|finalized|approved|confirmed|we\s+will\s+ship|let'?s\s+go\s+with)\b[^.;\n]*",
    re.IGNORECASE,
)
_ACTION_RE = re.compile(
    rf"\b([A-Z][a-z]+|I)\s+(?:(?:will|to|should|has\s+to|needs\s+to)\s+([^.;\n]+)"
    rf"|((?i:kal\s+tak|aaj|parso|(?:{_DAYS})\s+(?:ko|tak))\s+[^.;,\n]*?\b(?:karega|karegi|karenge|bhejega|bhejegi)\b))",
)
_UNASSIGNED = {
    "we",
    "i",
    "they",
    "it",
    "this",
    "that",
    "someone",
    "team",
    "standup",
    "note",
    "you",
    "he",
    "she",
}


def extract_note(request: TurnRequest) -> ProposedAction:
    """Only record owners and deadlines present in the source transcript."""
    transcript = request.transcript.strip()
    decisions = [match.group().strip() for match in _DECISION_RE.finditer(transcript)]
    items = []
    for match in _ACTION_RE.finditer(transcript):
        name, english, hinglish = match.groups()
        task = (english or hinglish).strip()
        owner = None if name.lower() in _UNASSIGNED else name
        deadline = _DUE_RE.search(task)
        due = (deadline[1] or deadline[2]) if deadline else None
        item = {"task": task, "owner": owner, "due": due}
        if item not in items:
            items.append(item)

    decision_count = f"{len(decisions)} decision" + ("" if len(decisions) == 1 else "s")
    item_count = f"{len(items)} action item" + ("" if len(items) == 1 else "s")
    summary = f"{decision_count} and {item_count} from {len(transcript.split())} words."
    lines = ["## Summary", summary, "", "## Decisions"]
    lines.extend(f"- {decision}" for decision in decisions or ["None explicitly stated"])
    lines.extend(["", "## Action Items"])
    for item in items:
        owner = f"**{item['owner']}**" if item["owner"] else "*(owner: unspecified)*"
        lines.append(f"- [ ] {item['task']} — {owner} (due: {item['due'] or 'unspecified'})")
    if not items:
        lines.append("- None explicitly stated")
    return ProposedAction(
        action_type="save_meeting_note",
        risk_tier="LOW",
        target_entity=f"meeting-{request.session_id}",
        payload={
            "markdown": "\n".join(lines),
            "decisions": decisions,
            "action_items": items,
            "offline_safe": True,
        },
        dry_run_diff=f"Meeting note with {decision_count} and {item_count}.",
    )
