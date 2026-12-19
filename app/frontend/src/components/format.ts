import type { GraphEdge, GraphNode, TurnResponse } from "../types";

export const CANONICAL_STAGES = [
  "io_edge_filter",
  "router_select",
  "guard_input_scan",
  "extract_note",
  "summarize",
  "verifier_gate",
  "hitl_or_commit",
  "meeting_history",
] as const;

export function formatMs(value?: number | null): string {
  if (typeof value !== "number" || Number.isNaN(value)) return "—";
  if (value >= 100) {
    return `${Math.round(value).toLocaleString("en-IN")} ms`;
  }
  return `${value.toFixed(1)} ms`;
}

export function formatMsBare(value?: number | null): string {
  if (typeof value !== "number" || Number.isNaN(value)) return "—";
  if (value >= 100) {
    return Math.round(value).toLocaleString("en-IN");
  }
  return value.toFixed(1);
}

export function formatInr(value?: number | null): string {
  if (typeof value !== "number" || Number.isNaN(value)) return "—";
  if (value === 0) return "₹0.000";
  if (value < 0.01) return `₹${value.toFixed(4)}`;
  return `₹${value.toFixed(3)}`;
}

export function formatInrLarge(value?: number | null): string {
  if (typeof value !== "number" || Number.isNaN(value)) return "—";
  return `₹${value.toLocaleString("en-IN", { maximumFractionDigits: 0 })}`;
}

export function formatPct(raw?: number | null, digits = 0): string {
  if (typeof raw !== "number" || Number.isNaN(raw)) return "—";
  const pct = raw > 0 && raw <= 1 ? raw * 100 : raw;
  return `${pct.toFixed(digits)}%`;
}

export function turnStatusLabel(status: TurnResponse["status"] | string): string {
  switch (status.toUpperCase()) {
    case "COMPLETED":
      return "Completed";
    case "NEEDS_APPROVAL":
      return "Needs approval";
    case "CLARIFY":
      return "Clarify";
    case "BLOCKED":
      return "Blocked";
    case "DEGRADED":
      return "Processed locally";
    default:
      return status;
  }
}

export function turnStatusTagClass(status: TurnResponse["status"] | string): string {
  switch (status.toUpperCase()) {
    case "COMPLETED":
      return "tag tag-positive";
    case "NEEDS_APPROVAL":
    case "CLARIFY":
    case "DEGRADED":
      return "tag tag-amber";
    case "BLOCKED":
      return "tag tag-negative";
    default:
      return "tag";
  }
}

export function guardStatusTagClass(status: string): string {
  const upper = status.toUpperCase();
  if (upper === "ALLOW") return "tag tag-positive";
  if (upper === "WARN") return "tag tag-amber";
  return "tag tag-negative";
}

export function verifierStatusTagClass(status: string): string {
  const upper = status.toUpperCase();
  if (upper === "PASS") return "tag tag-positive";
  if (upper === "ESCALATE") return "tag tag-amber";
  return "tag tag-negative";
}

export function costSourceLabel(source?: TurnResponse["cost_source"]): string {
  if (source === "provider_measured") return "measured";
  if (source === "estimated") return "est";
  if (source === "local") return "local";
  return "est";
}

export function tierDisplayLabel(tier: string): string {
  switch (tier) {
    case "input_checks":
      return "Input checks";
    case "tier1_fast":
      return "Tier 1 fast";
    case "tier2_frontier":
      return "Tier 2 frontier";
    case "degraded_local":
      return "Local fallback";
    default:
      return tier;
  }
}

export function getEdgeStatus(edge: GraphEdge): "ACTIVE" | "SUPERSEDED" {
  if (typeof edge.status === "string") {
    return edge.status.toUpperCase() === "SUPERSEDED" ? "SUPERSEDED" : "ACTIVE";
  }
  if (edge.active === false) return "SUPERSEDED";
  return "ACTIVE";
}

export function getEdgeSourceId(edge: GraphEdge): string {
  return edge.source_id ?? edge.source_node ?? edge.from_id ?? edge.from_node ?? "unknown";
}

export function getEdgeTargetId(edge: GraphEdge): string {
  return edge.target_id ?? edge.target_node ?? edge.to_id ?? edge.to_node ?? "unknown";
}

export function getEdgeProvenance(edge: GraphEdge): string {
  return edge.provenance ?? edge.source ?? "agent_inferred";
}

export function getNodeId(node: GraphNode): string {
  return node.node_id ?? node.id ?? node.label;
}

export function getNodeType(node: GraphNode): string {
  return node.node_type ?? node.type ?? "ActionRecord";
}

export function formatShortTime(ts?: string): string {
  if (!ts) return "—";
  const parsed = new Date(ts);
  if (Number.isNaN(parsed.getTime())) return ts;
  return parsed.toLocaleTimeString([], {
    hour12: false,
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  });
}

export function getGraphEdgeCounts(edges: GraphEdge[]): {
  active: number;
  superseded: number;
} {
  let active = 0;
  let superseded = 0;
  for (const edge of edges) {
    if (getEdgeStatus(edge) === "SUPERSEDED") {
      superseded += 1;
    } else {
      active += 1;
    }
  }
  return { active, superseded };
}
