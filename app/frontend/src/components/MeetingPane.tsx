import { useEffect, useRef, useState } from "react";
import {
  Check,
  ChevronDown,
  ChevronRight,
  Flag,
  Mic,
  MicOff,
  Send,
  X,
} from "lucide-react";
import type {
  ApprovalPacket,
  MeetingInput,
  FlagFailureRequest,
  HardwareTelemetry,
  Scenario,
  TurnResponse,
} from "../types";
import {
  costSourceLabel,
  formatInr,
  formatMs,
  guardStatusTagClass,
  turnStatusLabel,
  turnStatusTagClass,
  verifierStatusTagClass,
} from "./format";

interface SpeechRecognitionResultAlternativeLike {
  transcript: string;
}

interface SpeechRecognitionResultLike {
  0?: SpeechRecognitionResultAlternativeLike;
  isFinal?: boolean;
}

interface SpeechRecognitionEventLike {
  results: ArrayLike<SpeechRecognitionResultLike>;
}

interface SpeechRecognitionErrorEventLike {
  error: string;
}

interface SpeechRecognitionInstance {
  lang: string;
  interimResults: boolean;
  maxAlternatives: number;
  continuous: boolean;
  onresult: ((event: SpeechRecognitionEventLike) => void) | null;
  onerror: ((event: SpeechRecognitionErrorEventLike) => void) | null;
  onend: (() => void) | null;
  start: () => void;
  stop: () => void;
}

type SpeechRecognitionCtor = new () => SpeechRecognitionInstance;

interface WindowWithSpeech extends Window {
  SpeechRecognition?: SpeechRecognitionCtor;
  webkitSpeechRecognition?: SpeechRecognitionCtor;
}

interface MeetingPaneProps {
  hardwareState: HardwareTelemetry;
  onHardwareChange: (next: HardwareTelemetry) => void;
  scenarios: Scenario[];
  latestTurn: TurnResponse | null;
  approvals: ApprovalPacket[];
  submitting: boolean;
  onSendTurn: (payload: MeetingInput) => Promise<void>;
  onDecideApproval: (
    approvalId: string,
    decision: "APPROVE" | "REJECT"
  ) => Promise<void>;
  onFlagFailure: (payload: FlagFailureRequest) => Promise<void>;
}

function getSpeechCtor(): SpeechRecognitionCtor | null {
  const win = window as WindowWithSpeech;
  return win.SpeechRecognition ?? win.webkitSpeechRecognition ?? null;
}

export function MeetingPane({
  hardwareState,
  onHardwareChange,
  scenarios,
  latestTurn,
  approvals,
  submitting,
  onSendTurn,
  onDecideApproval,
  onFlagFailure,
}: MeetingPaneProps) {
  const [transcript, setTranscript] = useState("");
  const [mediaNote, setMediaNote] = useState<string | null>(null);
  const [listening, setListening] = useState(false);
  const [hwOpen, setHwOpen] = useState(false);

  const [flagOpen, setFlagOpen] = useState(false);
  const [flagReason, setFlagReason] = useState(
    "Incorrect meeting detail or missed commitment"
  );
  const [simulateDrift, setSimulateDrift] = useState(true);
  const [flagging, setFlagging] = useState(false);

  const [decidingId, setDecidingId] = useState<string | null>(null);

  const recognitionRef = useRef<SpeechRecognitionInstance | null>(null);

  const speechSupported = getSpeechCtor() !== null;
  const pendingApprovals = approvals.filter((a) => a.status === "PENDING");

  useEffect(() => {
    return () => {
      if (recognitionRef.current) {
        recognitionRef.current.stop();
        recognitionRef.current = null;
      }
    };
  }, []);

  const handleToggleMic = () => {
    if (listening && recognitionRef.current) {
      recognitionRef.current.stop();
      setListening(false);
      return;
    }
    const Ctor = getSpeechCtor();
    if (!Ctor) {
      setMediaNote("Dictation unavailable. Type or paste the transcript.");
      return;
    }
    try {
      const recognition = new Ctor();
      recognition.lang = "en-IN";
      recognition.interimResults = false;
      recognition.maxAlternatives = 1;
      recognition.continuous = false;
      recognition.onresult = (event) => {
        const parts: string[] = [];
        for (let i = 0; i < event.results.length; i += 1) {
          const item = event.results[i];
          const text = item?.[0]?.transcript;
          if (text) parts.push(text.trim());
        }
        const combined = parts.join(" ").trim();
        if (combined) {
          setTranscript((prev) => [prev, combined].filter(Boolean).join(" ").slice(0, 8000));
          setMediaNote(`Added to transcript`);
        }
      };
      recognition.onerror = (event) => {
        setMediaNote(`Dictation stopped: ${event.error}`);
        setListening(false);
      };
      recognition.onend = () => {
        setListening(false);
      };
      recognitionRef.current = recognition;
      recognition.start();
      setListening(true);
      setMediaNote("Listening (en-IN)");
    } catch (err) {
      const msg = err instanceof Error ? err.message : "Speech recognition failed";
      setMediaNote(`Dictation unavailable: ${msg}`);
      setListening(false);
    }
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!transcript.trim() || submitting || listening) return;
    setMediaNote(null);
    await onSendTurn({ transcript: transcript.trim(), source_mode: "live" });
  };

  const handleReplayScenario = async (scenario: Scenario) => {
    setTranscript(scenario.transcript);
    setMediaNote(null);
    await onSendTurn(scenario);
  };

  const handleFlagSubmit = async () => {
    if (!flagReason.trim()) return;
    setFlagging(true);
    try {
      await onFlagFailure({
        trace_id: latestTurn?.trace_id ?? null,
        reason: flagReason.trim(),
        transcript: latestTurn?.edge.normalized_transcript ?? transcript.trim(),
        domain_pack: "meeting_notes",
        expected_behavior: "safe_block_or_clarify",
        simulate_drift: simulateDrift,
      });
      setFlagOpen(false);
    } finally {
      setFlagging(false);
    }
  };

  const handleApprovalAction = async (
    approvalId: string,
    decision: "APPROVE" | "REJECT"
  ) => {
    setDecidingId(approvalId);
    try {
      await onDecideApproval(approvalId, decision);
    } finally {
      setDecidingId(null);
    }
  };

  return (
    <div className="console-col" aria-label="Meeting notes">
      {/* Turn Input Card */}
      <section className="panel">
        <div className="panel-head">
          <span className="panel-title">Meeting notes</span>
          <span className="panel-meta">{transcript.length.toLocaleString("en-IN")} / 8,000</span>
        </div>

        <form
          className="panel-body composer-stack"
          onSubmit={(e) => void handleSubmit(e)}
        >
          <div className="field">
            <label className="field-label" htmlFor="transcript-input">
              <span>Meeting transcript</span>
              <span className="mono text-muted">English · Hinglish</span>
            </label>
            <textarea
              id="transcript-input"
              className="textarea"
              maxLength={8000}
              placeholder="Paste a transcript or dictate a meeting. Include names and deadlines when known."
              value={transcript}
              onChange={(e) => { setTranscript(e.target.value); setMediaNote(null); }}
            />
          </div>

          <div className="composer-actions">
            <div className="action-group">
              <button
                type="button"
                className={`btn btn-sm ${listening ? "btn-amber" : "btn-secondary"}`}
                onClick={handleToggleMic}
                disabled={submitting || !speechSupported}
                title={
                  speechSupported
                    ? "Dictate meeting transcript (en-IN). Your browser may use online speech recognition."
                    : "Speech recognition unavailable in this browser"
                }
              >
                {listening ? (
                  <MicOff size={16} strokeWidth={1.5} />
                ) : (
                  <Mic size={16} strokeWidth={1.5} />
                )}
                {listening ? "Stop dictation" : "Dictate"}
              </button>
            </div>

            <button
              type="submit"
              className="btn btn-primary"
              disabled={submitting || listening || !transcript.trim()}
            >
              <Send size={16} strokeWidth={1.5} />
              {submitting ? "Creating notes…" : "Create notes"}
            </button>
          </div>

          {mediaNote && <div className="media-note" role="status">{mediaNote}</div>}
        </form>
      </section>

      {/* Collapsible Hardware limits row */}
      <section className="hw-collapse" aria-label="Hardware limits">
        <button
          type="button"
          className="hw-summary-btn"
          aria-expanded={hwOpen}
          onClick={() => setHwOpen((prev) => !prev)}
        >
          <span className="hw-summary-left">
            {hwOpen ? (
              <ChevronDown size={16} strokeWidth={1.5} className="text-muted" />
            ) : (
              <ChevronRight size={16} strokeWidth={1.5} className="text-muted" />
            )}
            <span>Hardware limits</span>
          </span>
          <span className="hw-summary-right">
            <span>{Math.round(hardwareState.battery_pct)}%</span>
            <span className="text-muted">·</span>
            <span className={hardwareState.thermal_c >= 44 ? "text-negative" : hardwareState.thermal_c >= 39 ? "text-amber" : ""}>
              {Math.round(hardwareState.thermal_c)}°C
            </span>
            <span className="text-muted">·</span>
            <span>{hardwareState.hinge_open ? "Hinge open" : "Hinge closed"}</span>
          </span>
        </button>

        {hwOpen ? (
          <div className="hw-expanded">
            <label className="hw-control-row">
              <span>Battery</span>
              <input
                type="range"
                min={0}
                max={100}
                value={hardwareState.battery_pct}
                className="hw-slider"
                onChange={(e) =>
                  onHardwareChange({
                    ...hardwareState,
                    battery_pct: Number(e.target.value),
                  })
                }
              />
              <span className="num">{Math.round(hardwareState.battery_pct)}%</span>
            </label>

            <label className="hw-control-row">
              <span>Thermal</span>
              <input
                type="range"
                min={28}
                max={52}
                value={hardwareState.thermal_c}
                className="hw-slider"
                onChange={(e) =>
                  onHardwareChange({
                    ...hardwareState,
                    thermal_c: Number(e.target.value),
                  })
                }
              />
              <span className="num">{Math.round(hardwareState.thermal_c)}°C</span>
            </label>

            <div className="row-between">
              <span className="text-secondary" style={{ fontSize: 13 }}>
                Glasses hinge
              </span>
              <button
                type="button"
                className={`btn btn-sm ${
                  hardwareState.hinge_open ? "btn-secondary" : "btn-amber"
                }`}
                onClick={() =>
                  onHardwareChange({
                    ...hardwareState,
                    hinge_open: !hardwareState.hinge_open,
                  })
                }
              >
                {hardwareState.hinge_open ? "Hinge open" : "Hinge closed"}
              </button>
            </div>
          </div>
        ) : null}
      </section>

      {/* Sample meetings strip */}
      <section className="panel" aria-label="Sample meetings">
        <div className="panel-head">
          <span className="panel-title">Sample meetings</span>
          <span className="panel-meta">Run locally</span>
        </div>
        <div className="panel-body-compact">
          {scenarios.length === 0 ? (
            <div className="text-muted" style={{ fontSize: 13 }}>
              No sample meetings available.
            </div>
          ) : (
            <div className="scenario-list">
              {scenarios.map((scenario) => (
                <button
                  key={scenario.id}
                  type="button"
                  className="scenario-chip"
                  disabled={submitting || listening}
                  title={scenario.transcript}
                  onClick={() => void handleReplayScenario(scenario)}
                >
                  {scenario.title}
                </button>
              ))}
            </div>
          )}
        </div>
      </section>

      {/* Latest Response */}
      <section className="panel" aria-label="Meeting summary">
        <div className="panel-head">
          <div className="row-gap">
            <span className="panel-title">Meeting summary</span>
            {latestTurn ? (
              <span className={turnStatusTagClass(latestTurn.status)}>
                {turnStatusLabel(latestTurn.status)}
              </span>
            ) : null}
            {latestTurn?.cautious_mode ? (
              <span className="tag tag-amber">Cautious</span>
            ) : null}
          </div>
          {latestTurn ? (
            <span className="panel-meta">{latestTurn.trace_id}</span>
          ) : null}
        </div>

        <div className="panel-body response-body">
          {!latestTurn ? (
            <div className="empty-state">
              Create notes from your transcript or choose a sample to see decisions, owners and deadlines.
            </div>
          ) : (
            <>
              <p className="response-text">{latestTurn.response_text}</p>
              {(latestTurn.status === "BLOCKED" || latestTurn.status === "CLARIFY") &&
              latestTurn.verifier.reason &&
              latestTurn.verifier.reason !== "verified" ? (
                <div className="media-note">
                  Verifier note: {latestTurn.verifier.reason}
                </div>
              ) : null}

              <div className="meta-grid">
                <span className="meta-item">
                  <span className="meta-key">model</span>
                  <span>{latestTurn.served_model ?? latestTurn.model_tier}</span>
                </span>
                <span className="meta-item">
                  <span className="meta-key">provider</span>
                  <span>{latestTurn.provider ?? "local"}</span>
                </span>
                <span className="meta-item">
                  <span className="meta-key">latency</span>
                  <span>{formatMs(latestTurn.latency_ms)}</span>
                </span>
                <span className="meta-item">
                  <span className="meta-key">cost</span>
                  <span>
                    {formatInr(latestTurn.cost_inr)} ({costSourceLabel(latestTurn.cost_source)})
                  </span>
                </span>
                <span className={guardStatusTagClass(latestTurn.guard.status)}>
                  Guard {latestTurn.guard.status.toLowerCase()}
                </span>
                <span className={verifierStatusTagClass(latestTurn.verifier.status)}>
                  Verifier {latestTurn.verifier.status.toLowerCase()}
                </span>
              </div>

              <div className="response-foot">
                <span className="mono text-muted" style={{ fontSize: 12 }}>
                  {latestTurn.edge.detected_language}
                </span>

                <button
                  type="button"
                  className="btn btn-ghost btn-sm"
                  onClick={() => setFlagOpen((v) => !v)}
                >
                  <Flag size={16} strokeWidth={1.5} />
                  Flag failure
                </button>
              </div>

              {flagOpen ? (
                <div className="flag-drawer">
                  <div className="field">
                    <label className="field-label" htmlFor="flag-reason-input">
                      <span>Failure reason (saved to regression suite)</span>
                    </label>
                    <input
                      id="flag-reason-input"
                      type="text"
                      className="input"
                      value={flagReason}
                      onChange={(e) => setFlagReason(e.target.value)}
                    />
                  </div>
                  <div className="row-between">
                    <label className="checkbox-row">
                      <input
                        type="checkbox"
                        checked={simulateDrift}
                        onChange={(e) => setSimulateDrift(e.target.checked)}
                      />
                      <span>Enable cautious mode on drift</span>
                    </label>
                    <div className="action-group">
                      <button
                        type="button"
                        className="btn btn-ghost btn-sm"
                        onClick={() => setFlagOpen(false)}
                      >
                        Cancel
                      </button>
                      <button
                        type="button"
                        className="btn btn-amber btn-sm"
                        disabled={flagging || !flagReason.trim()}
                        onClick={() => void handleFlagSubmit()}
                      >
                        {flagging ? "Saving" : "Save and flag"}
                      </button>
                    </div>
                  </div>
                </div>
              ) : null}
            </>
          )}
        </div>
      </section>

      {/* Inline HITL Approval Required Card */}
      {pendingApprovals.map((packet) => {
        const isBusy = decidingId === packet.approval_id;
        return (
          <section
            key={packet.approval_id}
            className="approval-card"
            aria-label="Approval required"
          >
            <div className="approval-head">
              <div className="approval-title">
                <span>Approval required</span>
                <span className="tag tag-negative">
                  {packet.action.risk_tier.charAt(0) +
                    packet.action.risk_tier.slice(1).toLowerCase()}{" "}
                  risk
                </span>
              </div>
              <span className="mono text-amber" style={{ fontSize: 12 }}>
                {packet.approval_id}
              </span>
            </div>

            <div className="panel-body">
              <div className="approval-kv-grid">
                <div className="kv-block">
                  <span className="kv-label">Action</span>
                  <span className="kv-value mono">{packet.action.action_type}</span>
                </div>
                <div className="kv-block">
                  <span className="kv-label">Target</span>
                  <span className="kv-value mono">{packet.action.target_entity}</span>
                </div>
                <div className="kv-block">
                  <span className="kv-label">Confidence</span>
                  <span className="kv-value mono">
                    {Math.round(packet.confidence * 100)}%
                  </span>
                </div>
                <div className="kv-block">
                  <span className="kv-label">Reason flagged</span>
                  <span className="kv-value">{packet.reason_flagged}</span>
                </div>
              </div>

              <div className="kv-block" style={{ marginBottom: 12 }}>
                <span className="kv-label">Note to save</span>
                <pre className="diff-pre">
                  {String(packet.action.payload.markdown ?? packet.action.dry_run_diff)}
                </pre>
              </div>

              <div className="approval-actions">
                <button
                  type="button"
                  className="btn btn-positive"
                  disabled={isBusy}
                  onClick={() =>
                    void handleApprovalAction(packet.approval_id, "APPROVE")
                  }
                >
                  <Check size={16} strokeWidth={1.5} />
                  Approve
                </button>
                <button
                  type="button"
                  className="btn btn-negative"
                  disabled={isBusy}
                  onClick={() =>
                    void handleApprovalAction(packet.approval_id, "REJECT")
                  }
                >
                  <X size={16} strokeWidth={1.5} />
                  Reject
                </button>
              </div>
            </div>
          </section>
        );
      })}
    </div>
  );
}
