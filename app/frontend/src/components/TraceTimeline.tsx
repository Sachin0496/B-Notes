import { useMemo, useState } from "react";
import { ChevronDown, ChevronRight } from "lucide-react";
import type { TraceSpan, TurnResponse } from "../types";
import {
  CANONICAL_STAGES,
  costSourceLabel,
  formatInr,
  formatMs,
  guardStatusTagClass,
  tierDisplayLabel,
  turnStatusLabel,
  turnStatusTagClass,
  verifierStatusTagClass,
} from "./format";

interface TraceTimelineProps {
  turns: TurnResponse[];
  selectedTraceId: string | null;
  onSelectTrace: (traceId: string) => void;
  recentServerTraces?: Array<Record<string, unknown>>;
}

interface WaterfallItem {
  stage: string;
  span: TraceSpan | null;
  start: number;
  dur: number;
  status: TraceSpan["status"];
}

function statusBarClass(status: TraceSpan["status"]): string {
  if (status === "OK") return "ok";
  if (status === "WARN") return "warn";
  if (status === "BLOCK" || status === "ERROR") return "block";
  return "skipped";
}

function statusWord(status: TraceSpan["status"]): string {
  switch (status) {
    case "OK":
      return "ok";
    case "WARN":
      return "warn";
    case "BLOCK":
      return "block";
    case "ERROR":
      return "error";
    default:
      return "skipped";
  }
}

function statusWordClass(status: TraceSpan["status"]): string {
  if (status === "OK") return "ok";
  if (status === "WARN") return "warn";
  if (status === "BLOCK" || status === "ERROR") return "block";
  return "";
}

function normalizeStageOrder(spans: TraceSpan[], traceId: string): WaterfallItem[] {
  const byStage = new Map<string, TraceSpan[]>();
  for (const span of spans) {
    const existing = byStage.get(span.stage) ?? [];
    existing.push(span);
    byStage.set(span.stage, existing);
  }

  const ordered: Array<{ stage: string; span: TraceSpan | null }> = [];
  const usedStages = new Set<string>();

  for (const canonical of CANONICAL_STAGES) {
    const list = byStage.get(canonical);
    if (list && list.length > 0) {
      usedStages.add(canonical);
      for (const s of list) {
        ordered.push({ stage: canonical, span: s });
      }
    } else {
      ordered.push({ stage: canonical, span: null });
    }
  }

  for (const span of spans) {
    if (!usedStages.has(span.stage)) {
      ordered.push({ stage: span.stage, span });
    }
  }

  let cursor = 0;
  return ordered.map(({ stage, span }) => {
    const dur = span ? Math.max(span.latency_ms, 0) : 0;
    const start = cursor;
    cursor += dur;
    return {
      stage,
      span:
        span ??
        (traceId
          ? null
          : null),
      start,
      dur,
      status: span ? span.status : "SKIPPED",
    };
  });
}

function parseServerSpans(raw: Record<string, unknown> | undefined): {
  traceId: string;
  status: string;
  latencyMs: number;
  costInr: number;
  modelTier: string;
  servedModel?: string;
  provider?: string;
  spans: TraceSpan[];
} | null {
  if (!raw) return null;
  const traceId = typeof raw.trace_id === "string" ? raw.trace_id : "";
  if (!traceId) return null;
  const rawSpans = Array.isArray(raw.spans) ? raw.spans : [];
  const spans: TraceSpan[] = rawSpans
    .filter((item): item is Record<string, unknown> => Boolean(item) && typeof item === "object")
    .map((item) => ({
      trace_id: typeof item.trace_id === "string" ? item.trace_id : traceId,
      stage: typeof item.stage === "string" ? item.stage : "unknown",
      status:
        item.status === "OK" ||
        item.status === "WARN" ||
        item.status === "BLOCK" ||
        item.status === "SKIPPED" ||
        item.status === "ERROR"
          ? item.status
          : "OK",
      latency_ms: typeof item.latency_ms === "number" ? item.latency_ms : 0,
      model_tier:
        item.model_tier === "input_checks" ||
        item.model_tier === "tier1_fast" ||
        item.model_tier === "tier2_frontier" ||
        item.model_tier === "degraded_local"
          ? item.model_tier
          : "degraded_local",
      tokens_in: typeof item.tokens_in === "number" ? item.tokens_in : 0,
      tokens_out: typeof item.tokens_out === "number" ? item.tokens_out : 0,
      cost_inr: typeof item.cost_inr === "number" ? item.cost_inr : 0,
      input_summary: typeof item.input_summary === "string" ? item.input_summary : "",
      output_summary: typeof item.output_summary === "string" ? item.output_summary : "",
      timestamp: typeof item.timestamp === "string" ? item.timestamp : "",
    }));

  return {
    traceId,
    status: typeof raw.status === "string" ? raw.status : "COMPLETED",
    latencyMs: typeof raw.latency_ms === "number" ? raw.latency_ms : 0,
    costInr: typeof raw.cost_inr === "number" ? raw.cost_inr : 0,
    modelTier: typeof raw.model_tier === "string" ? raw.model_tier : "degraded_local",
    servedModel: typeof raw.served_model === "string" ? raw.served_model : undefined,
    provider: typeof raw.provider === "string" ? raw.provider : undefined,
    spans,
  };
}

export function TraceTimeline({
  turns,
  selectedTraceId,
  onSelectTrace,
  recentServerTraces = [],
}: TraceTimelineProps) {
  const [expandedKey, setExpandedKey] = useState<string | null>(null);

  const activeTurn = useMemo(() => {
    if (turns.length === 0) return null;
    if (selectedTraceId) {
      const found = turns.find((t) => t.trace_id === selectedTraceId);
      if (found) return found;
    }
    return turns[0] ?? null;
  }, [turns, selectedTraceId]);

  const fallbackServerTrace = useMemo(() => {
    if (activeTurn) return null;
    if (selectedTraceId) {
      const match = recentServerTraces.find((t) => t.trace_id === selectedTraceId);
      if (match) return parseServerSpans(match);
    }
    return parseServerSpans(recentServerTraces[0]);
  }, [activeTurn, recentServerTraces, selectedTraceId]);

  const traceId = activeTurn?.trace_id ?? fallbackServerTrace?.traceId ?? "";
  const rawSpans = activeTurn?.spans ?? fallbackServerTrace?.spans ?? [];
  const totalLatency = activeTurn?.latency_ms ?? fallbackServerTrace?.latencyMs ?? 0;

  const { items, maxSpanTotal } = useMemo(() => {
    const built = normalizeStageOrder(rawSpans, traceId);
    const sumDur = built.reduce((acc, row) => acc + row.dur, 0);
    return {
      items: built,
      maxSpanTotal: Math.max(sumDur, totalLatency, 1),
    };
  }, [rawSpans, traceId, totalLatency]);

  const hasTrace = Boolean(activeTurn || fallbackServerTrace);

  return (
    <section className="panel" aria-label="Pipeline waterfall">
      <div className="panel-head">
        <div className="row-gap">
          <span className="panel-title">Pipeline waterfall</span>
          {hasTrace ? (
            <span className={turnStatusTagClass(activeTurn?.status ?? fallbackServerTrace?.status ?? "COMPLETED")}>
              {turnStatusLabel(activeTurn?.status ?? fallbackServerTrace?.status ?? "COMPLETED")}
            </span>
          ) : null}
        </div>

        <div className="waterfall-head-right">
          {turns.length > 1 ? (
            <select
              className="select mono"
              aria-label="Select turn trace"
              style={{ width: "auto", minWidth: 200 }}
              value={activeTurn?.trace_id ?? ""}
              onChange={(e) => {
                setExpandedKey(null);
                onSelectTrace(e.target.value);
              }}
            >
              {turns.map((turn, idx) => (
                <option key={turn.trace_id} value={turn.trace_id}>
                  #{turns.length - idx} · {turnStatusLabel(turn.status)} · {formatMs(turn.latency_ms)}
                </option>
              ))}
            </select>
          ) : null}
          <span className="panel-meta">
            {hasTrace ? `${formatMs(totalLatency)} total` : "8 stages"}
          </span>
        </div>
      </div>

      <div className="panel-body">
        {hasTrace ? (
          <div className="waterfall-summary">
            <div className="row-gap">
              <span className="mono text-primary">{traceId}</span>
              <span className="tag tag-muted">
                {tierDisplayLabel(activeTurn?.model_tier ?? fallbackServerTrace?.modelTier ?? "degraded_local")}
              </span>
              {(activeTurn?.served_model ?? fallbackServerTrace?.servedModel) ? (
                <span className="mono text-muted">
                  {activeTurn?.served_model ?? fallbackServerTrace?.servedModel}
                </span>
              ) : null}
            </div>
            <div className="row-gap">
              <span className="mono text-secondary">
                {formatInr(activeTurn?.cost_inr ?? fallbackServerTrace?.costInr ?? 0)}
                {activeTurn?.cost_source ? ` · ${costSourceLabel(activeTurn.cost_source)}` : ""}
              </span>
              {activeTurn ? (
                <>
                  <span className={guardStatusTagClass(activeTurn.guard.status)}>
                    Guard {activeTurn.guard.status.toLowerCase()}
                  </span>
                  <span className={verifierStatusTagClass(activeTurn.verifier.status)}>
                    Verifier {activeTurn.verifier.status.toLowerCase()}
                  </span>
                </>
              ) : null}
            </div>
          </div>
        ) : (
          <div className="waterfall-summary">
            <span className="text-muted">
              Create notes or choose a sample to see processing times and costs.
            </span>
          </div>
        )}

        <div className="waterfall-list">
          {items.map((item, idx) => {
            const rowKey = `${item.stage}-${idx}`;
            const isExpanded = expandedKey === rowKey && item.span !== null;
            const leftPct = hasTrace ? (item.start / maxSpanTotal) * 100 : 0;
            const widthPct = hasTrace && item.span && item.status !== "SKIPPED"
              ? Math.max((item.dur / maxSpanTotal) * 100, 1.5)
              : 0;
            const clampedLeft = Math.min(leftPct, 98);
            const clampedWidth = Math.min(widthPct, 100 - clampedLeft);

            return (
              <div
                key={rowKey}
                className={`waterfall-row ${isExpanded ? "expanded" : ""}`}
              >
                <button
                  type="button"
                  className="waterfall-btn"
                  disabled={!item.span}
                  aria-expanded={isExpanded}
                  onClick={() => setExpandedKey(isExpanded ? null : rowKey)}
                >
                  <span className={`wf-stage ${item.span ? "" : "muted"}`}>
                    {item.span ? (
                      isExpanded ? (
                        <ChevronDown size={16} strokeWidth={1.5} className="text-muted" />
                      ) : (
                        <ChevronRight size={16} strokeWidth={1.5} className="text-muted" />
                      )
                    ) : (
                      <span style={{ width: 16, display: "inline-block" }} />
                    )}
                    <span title={item.stage}>{item.stage}</span>
                  </span>

                  <span className="wf-track" aria-hidden="true">
                    {clampedWidth > 0 ? (
                      <span
                        className={`wf-bar ${statusBarClass(item.status)}`}
                        style={{
                          left: `${clampedLeft}%`,
                          width: `${clampedWidth}%`,
                        }}
                      />
                    ) : null}
                  </span>

                  <span className="wf-ms">
                    {item.span ? formatMs(item.span.latency_ms) : "—"}
                  </span>

                  <span className={`wf-status ${statusWordClass(item.status)}`}>
                    {hasTrace ? statusWord(item.status) : "idle"}
                  </span>
                </button>

                {isExpanded && item.span ? (
                  <div className="wf-detail">
                    <div className="wf-detail-meta">
                      <span>{tierDisplayLabel(item.span.model_tier)}</span>
                      <span>
                        Tokens {item.span.tokens_in} in / {item.span.tokens_out} out
                      </span>
                      <span>Cost {formatInr(item.span.cost_inr)}</span>
                    </div>
                    <div className="wf-detail-io">
                      <span className="text-muted">Input</span>
                      <span>{item.span.input_summary || "—"}</span>
                    </div>
                    <div className="wf-detail-io">
                      <span className="text-muted">Output</span>
                      <span>{item.span.output_summary || "—"}</span>
                    </div>
                  </div>
                ) : null}
              </div>
            );
          })}
        </div>
      </div>
    </section>
  );
}
