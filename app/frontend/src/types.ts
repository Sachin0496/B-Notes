export type DomainPack = "meeting_notes";
export type RiskTier = "LOW";
export type ModelTier =
  | "input_checks"
  | "tier1_fast"
  | "tier2_frontier"
  | "degraded_local";
export type GuardStatus = "ALLOW" | "WARN" | "BLOCK";
export type VerifierStatus = "PASS" | "REJECT" | "ESCALATE";
export type SourceMode = "live" | "replay" | "dirty_test";
export type TurnStatus =
  | "COMPLETED"
  | "NEEDS_APPROVAL"
  | "CLARIFY"
  | "BLOCKED"
  | "DEGRADED";

export type ActionType = "save_meeting_note";
export type ProvenanceSource = "user_utterance";
export type NodeType = "Session" | "ActionRecord";

export interface HardwareTelemetry {
  battery_pct: number;
  thermal_c: number;
  hinge_open: boolean;
  offline_mode: boolean;
}

export interface TurnRequest {
  session_id: string;
  user_id: string;
  domain_pack: DomainPack;
  transcript: string;
  source_mode: SourceMode;
  hardware_state: HardwareTelemetry;
}

export interface EdgeFilterResult {
  normalized_transcript: string;
  detected_language: string;
  should_short_circuit: boolean;
  reason: string;
}

export interface GuardVerdict {
  status: GuardStatus;
  threat_categories: string[];
  confidence: number;
  reason: string;
  scanned_channels: string[];
  guard_model_used: string;
  latency_ms: number;
}

export interface ProposedAction {
  action_id: string;
  action_type: ActionType;
  risk_tier: RiskTier;
  target_entity: string;
  payload: Record<string, unknown>;
  dry_run_diff: string;
  reversible: boolean;
  confidence: number;
}

export interface VerifierVerdict {
  status: VerifierStatus;
  checks_passed: string[];
  checks_failed: string[];
  reason: string;
  verifier_model_used: string;
  latency_ms: number;
}

export interface ApprovalPacket {
  approval_id: string;
  session_id: string;
  action: ProposedAction;
  evidence_summary: string;
  confidence: number;
  reason_flagged: string;
  status: "PENDING" | "APPROVED" | "REJECTED";
  created_at: string;
  resolved_at?: string | null;
  resolution_note?: string | null;
}

export interface TraceSpan {
  trace_id: string;
  stage: string;
  status: "OK" | "WARN" | "BLOCK" | "SKIPPED" | "ERROR";
  latency_ms: number;
  model_tier: ModelTier;
  tokens_in: number;
  tokens_out: number;
  cost_inr: number;
  input_summary: string;
  output_summary: string;
  timestamp: string;
}

export interface TurnResponse {
  trace_id: string;
  session_id: string;
  domain_pack: DomainPack;
  status: TurnStatus;
  response_text: string;
  edge: EdgeFilterResult;
  guard: GuardVerdict;
  verifier: VerifierVerdict;
  model_tier: ModelTier;
  provider?: string;
  served_model?: string;
  cost_source?: "provider_measured" | "estimated" | "local";
  cost_inr: number;
  brute_force_baseline_inr: number;
  latency_ms: number;
  graph_diff: Record<string, unknown>;
  executed_actions: Array<Record<string, unknown>>;
  pending_approvals: ApprovalPacket[];
  spans: TraceSpan[];
  cautious_mode: boolean;
}

export interface ApprovalDecisionRequest {
  decision: "APPROVE" | "REJECT";
}

export interface ApprovalDecisionResponse {
  approval_id: string;
  status: "PENDING" | "APPROVED" | "REJECTED";
  entry?: LedgerEntry | null;
  resolution_note: string;
}

export interface FlagFailureRequest {
  trace_id?: string | null;
  reason: string;
  transcript: string;
  domain_pack: DomainPack;
  expected_behavior: string;
  simulate_drift: boolean;
}

export interface FlagFailureResponse {
  cautious_mode: boolean;
  captured_case_id: string;
  total_eval_cases: number;
  appended: boolean;
}

export interface ModeToggleRequest {
  simulate_429_offline?: boolean;
  cautious_mode?: boolean;
}

export interface ModeToggleResponse {
  simulate_429_offline: boolean;
  cautious_mode: boolean;
  domain_pack: DomainPack;
}

export interface HardwareSpecs {
  chipset?: string;
  storage_gb?: number;
  audio?: string;
  battery_hours?: number;
  price_inr_early?: number;
  price_inr_regular?: number;
  [key: string]: unknown;
}

export interface TrackLimits {
  max_latency_ms?: number;
  max_cost_inr?: number;
  min_accuracy?: number;
  [key: string]: unknown;
}

export interface HealthData {
  status: string;
  active_provider: "gemini" | "openai" | "anthropic" | "fireworks" | "local" | string;
  model_configured?: string;
  cautious_mode: boolean;
  simulate_429_offline: boolean;
  hardware_specs: HardwareSpecs;
  track_limits: TrackLimits;
  total_eval_cases: number;
}

export interface Scenario {
  id: string;
  title: string;
  domain_pack: DomainPack;
  transcript: string;
  source_mode: SourceMode;
  hardware_state: Partial<HardwareTelemetry>;
}

export type MeetingInput = Pick<TurnRequest, "transcript" | "source_mode"> & {
  hardware_state?: Partial<HardwareTelemetry>;
};

export interface GraphNode {
  node_id?: string;
  id?: string;
  node_type?: NodeType | string;
  type?: NodeType | string;
  label: string;
  properties?: Record<string, unknown>;
  created_at?: string;
  updated_at?: string;
}

export interface GraphEdge {
  edge_id?: string;
  id?: string;
  source_id?: string;
  source_node?: string;
  from_id?: string;
  from_node?: string;
  target_id?: string;
  target_node?: string;
  to_id?: string;
  to_node?: string;
  relation: string;
  status?: "ACTIVE" | "SUPERSEDED" | string;
  active?: boolean;
  provenance?: ProvenanceSource | string;
  source?: ProvenanceSource | string;
  confidence?: number;
  slot_key?: string | null;
  superseded_by?: string | null;
  created_at?: string;
  timestamp?: string;
  updated_at?: string;
}

export interface GraphSnapshot {
  session_id: string;
  nodes: GraphNode[];
  edges: GraphEdge[];
  active_edges?: number;
  superseded_edges?: number;
  stats?: Record<string, unknown>;
}

export interface LedgerEntry {
  entry_id?: string;
  id?: string;
  session_id: string;
  action_id?: string;
  action_type: ActionType | string;
  target_entity: string;
  payload?: Record<string, unknown>;
  dry_run_diff?: string;
  status?: string;
  reversible?: boolean;
  approval_id?: string | null;
  created_at?: string;
  timestamp?: string;
}

export interface StageLatencyStat {
  stage: string;
  count?: number;
  p50_ms?: number;
  p95_ms?: number;
  avg_ms?: number;
  max_ms?: number;
}

export interface TelemetryMetrics {
  total_turns: number;
  p50_latency_ms?: number;
  p95_latency_ms?: number;
  avg_latency_ms?: number;
  p50_ms?: number;
  p95_ms?: number;
  avg_cost_inr: number;
  baseline_cost_inr?: number;
  brute_force_baseline_inr?: number;
  avg_brute_force_baseline_inr?: number;
  savings_pct?: number;
  savings_vs_baseline_pct?: number;
  tier_mix?: Record<string, number>;
  tier_counts?: Record<string, number>;
  tier_distribution?: Record<string, number>;
  served_models?: Record<string, number>;
  measured_cost_turns?: number;
  last_provider?: string;
  cautious_mode?: boolean;
  drift_error_rate?: number;
  recent_traces?: Array<Record<string, unknown>>;
  stage_latencies?:
    | StageLatencyStat[]
    | Record<
        string,
        {
          count?: number;
          p50_ms?: number;
          p95_ms?: number;
          avg_ms?: number;
          max_ms?: number;
        }
      >;
  per_stage_latency?:
    | StageLatencyStat[]
    | Record<
        string,
        {
          count?: number;
          p50_ms?: number;
          p95_ms?: number;
          avg_ms?: number;
          max_ms?: number;
        }
      >;
  unit_economics?: {
    daily_tasks?: number;
    routed_daily_cost_inr?: number;
    baseline_daily_cost_inr?: number;
    daily_savings_inr?: number;
    monthly_savings_inr?: number;
    annual_savings_inr?: number;
    assumptions?: Record<string, unknown> | string[];
    [key: string]: unknown;
  };
  assumptions?: Record<string, unknown>;
  drift_status?: {
    cautious_mode?: boolean;
    recent_error_rate?: number;
    [key: string]: unknown;
  };
}

export interface EvalCategoryBreakdown {
  category: string;
  total: number;
  passed: number;
  pass_rate?: number;
  avg_latency_ms?: number;
  avg_cost_inr?: number;
}

export interface EvalTrackCheck {
  name: string;
  passed: boolean;
  actual: string | number;
  limit: string | number;
}

export interface EvalCaseResult {
  case_id: string;
  category?: string;
  passed: boolean;
  expected?: string;
  actual?: string;
  latency_ms?: number;
  cost_inr?: number;
  reason?: string;
}

export interface EvalReport {
  run_id?: string;
  timestamp?: string;
  total_cases: number;
  passed_cases: number;
  failed_cases?: number;
  pass_rate: number;
  avg_latency_ms?: number;
  p95_latency_ms?: number;
  avg_cost_inr?: number;
  regression_cases_count?: number;
  base_cases_count?: number;
  track_checks?:
    | EvalTrackCheck[]
    | Record<
        string,
        {
          passed: boolean;
          actual?: number | string;
          limit?: number | string;
        }
      >;
  track_limits_passed?: boolean;
  category_breakdown?:
    | EvalCategoryBreakdown[]
    | Record<
        string,
        {
          total: number;
          passed: number;
          pass_rate?: number;
          avg_latency_ms?: number;
          avg_cost_inr?: number;
        }
      >;
  cases?: EvalCaseResult[];
  failures?: EvalCaseResult[];
}

export interface ApiErrorBody {
  code: string;
  message: string;
  details?: unknown;
}

export interface ApiErrorEnvelope {
  error: ApiErrorBody;
}
