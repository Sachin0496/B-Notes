import { useMemo } from "react";
import type { GraphSnapshot, LedgerEntry, TurnResponse } from "../types";
import {
  formatInr,
  formatMs,
  getEdgeProvenance,
  getEdgeSourceId,
  getEdgeStatus,
  getEdgeTargetId,
  getNodeId,
  turnStatusLabel,
  turnStatusTagClass,
} from "./format";

interface OverviewPanelProps {
  graph: GraphSnapshot | null;
  ledger: LedgerEntry[];
  turns: TurnResponse[];
  recentServerTraces?: Array<Record<string, unknown>>;
  onSelectTrace: (traceId: string) => void;
  onSwitchTab: (tab: "graph" | "ledger") => void;
}

interface RecentTurnRow {
  traceId: string;
  label: string;
  model: string;
  costInr: number;
  latencyMs: number;
  status: string;
  kind: "turn" | "ledger";
}

export function OverviewPanel({
  graph,
  ledger,
  turns,
  recentServerTraces = [],
  onSelectTrace,
  onSwitchTab,
}: OverviewPanelProps) {
  const nodeLabelMap = useMemo(() => {
    const map = new Map<string, string>();
    for (const node of graph?.nodes ?? []) {
      map.set(getNodeId(node), node.label);
    }
    return map;
  }, [graph]);

  const recentEdges = useMemo(() => {
    const edges = graph?.edges ?? [];
    return edges.slice(0, 6);
  }, [graph]);

  const activityRows = useMemo<RecentTurnRow[]>(() => {
    const rows: RecentTurnRow[] = [];
    for (const entry of ledger.slice(0, 4)) {
      rows.push({
        traceId: entry.action_id ?? entry.entry_id ?? entry.id ?? "",
        label: `${entry.action_type} · ${entry.target_entity}`,
        model: entry.approval_id ? "HITL approved" : "Committed",
        costInr: 0,
        latencyMs: 0,
        status: entry.status ?? "COMPLETED",
        kind: "ledger",
      });
    }

    const seen = new Set<string>();
    for (const turn of turns.slice(0, 6)) {
      seen.add(turn.trace_id);
      rows.push({
        traceId: turn.trace_id,
        label: turn.trace_id,
        model: turn.served_model ?? turn.model_tier,
        costInr: turn.cost_inr,
        latencyMs: turn.latency_ms,
        status: turn.status,
        kind: "turn",
      });
    }

    if (turns.length === 0) {
      for (const raw of recentServerTraces.slice(0, 6)) {
        const tid = typeof raw.trace_id === "string" ? raw.trace_id : "";
        if (!tid || seen.has(tid)) continue;
        rows.push({
          traceId: tid,
          label: tid,
          model:
            typeof raw.served_model === "string"
              ? raw.served_model
              : typeof raw.model_tier === "string"
              ? raw.model_tier
              : "local",
          costInr: typeof raw.cost_inr === "number" ? raw.cost_inr : 0,
          latencyMs: typeof raw.latency_ms === "number" ? raw.latency_ms : 0,
          status: typeof raw.status === "string" ? raw.status : "COMPLETED",
          kind: "turn",
        });
      }
    }

    return rows.slice(0, 8);
  }, [ledger, turns, recentServerTraces]);

  return (
    <div className="overview-grid">
      <div className="sub-block">
        <div className="sub-head">
          <span className="sub-title">Context graph changes</span>
          <button
            type="button"
            className="btn btn-ghost btn-sm"
            onClick={() => onSwitchTab("graph")}
          >
            View all
          </button>
        </div>

        {recentEdges.length === 0 ? (
          <div className="empty-state">
            Saved notes and earlier versions will appear here.
          </div>
        ) : (
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Target</th>
                  <th>Source</th>
                  <th className="num">State</th>
                </tr>
              </thead>
              <tbody>
                {recentEdges.map((edge, idx) => {
                  const status = getEdgeStatus(edge);
                  const tgtId = getEdgeTargetId(edge);
                  const srcId = getEdgeSourceId(edge);
                  const tgtLabel = nodeLabelMap.get(tgtId) ?? tgtId;
                  const srcLabel = nodeLabelMap.get(srcId) ?? srcId;
                  const provenance = getEdgeProvenance(edge);
                  const key = edge.edge_id ?? edge.id ?? `${srcId}-${tgtId}-${idx}`;
                  return (
                    <tr
                      key={key}
                      className={status === "SUPERSEDED" ? "row-superseded" : undefined}
                    >
                      <td>
                        <div className="cell-primary">{tgtLabel}</div>
                        <div className="text-muted" style={{ fontSize: 12 }}>
                          {srcLabel} · {edge.relation}
                        </div>
                      </td>
                      <td className="cell-mono">{provenance}</td>
                      <td className="num">
                        <span
                          className={`tag ${
                            status === "SUPERSEDED" ? "tag-amber" : "tag-positive"
                          }`}
                        >
                          {status === "SUPERSEDED" ? "Superseded" : "Active"}
                        </span>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </div>

      <div className="sub-block">
        <div className="sub-head">
          <span className="sub-title">Recent ledger writes and turns</span>
          <button
            type="button"
            className="btn btn-ghost btn-sm"
            onClick={() => onSwitchTab("ledger")}
          >
            Open ledger
          </button>
        </div>

        {activityRows.length === 0 ? (
          <div className="empty-state">
            No turns or sandboxed ledger writes recorded yet
          </div>
        ) : (
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Event</th>
                  <th>Model or status</th>
                  <th className="num">Cost</th>
                </tr>
              </thead>
              <tbody>
                {activityRows.map((row, idx) => (
                  <tr
                    key={`${row.kind}-${row.traceId}-${idx}`}
                    className={row.kind === "turn" && row.traceId ? "row-clickable" : undefined}
                    onClick={() => {
                      if (row.kind === "turn" && row.traceId) {
                        onSelectTrace(row.traceId);
                      }
                    }}
                  >
                    <td>
                      <div className={row.kind === "turn" ? "cell-mono cell-primary" : "cell-primary"}>
                        {row.label}
                      </div>
                      <div className="text-muted cell-mono" style={{ fontSize: 12 }}>
                        {row.kind === "ledger" ? "Ledger write" : formatMs(row.latencyMs)}
                      </div>
                    </td>
                    <td>
                      {row.kind === "ledger" ? (
                        <span className="tag tag-positive">{row.model}</span>
                      ) : (
                        <div className="stack-sm" style={{ gap: 4 }}>
                          <span className="cell-mono" style={{ fontSize: 12 }}>
                            {row.model}
                          </span>
                          <div>
                            <span className={turnStatusTagClass(row.status)}>
                              {turnStatusLabel(row.status)}
                            </span>
                          </div>
                        </div>
                      )}
                    </td>
                    <td className="num">
                      {row.kind === "ledger" ? "—" : formatInr(row.costInr)}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </div>
  );
}
