import type { StageLatencyStat, TelemetryMetrics } from "../types";
import {
  formatInr,
  formatInrLarge,
  formatMs,
  tierDisplayLabel,
} from "./format";

interface TelemetryPanelProps {
  telemetry: TelemetryMetrics | null;
}

function normalizeStageStats(
  raw: TelemetryMetrics["stage_latencies"] | TelemetryMetrics["per_stage_latency"]
): StageLatencyStat[] {
  if (!raw) return [];
  if (Array.isArray(raw)) return raw;
  return Object.entries(raw).map(([stage, stats]) => ({
    stage,
    count: stats.count,
    p50_ms: stats.p50_ms,
    p95_ms: stats.p95_ms,
    avg_ms: stats.avg_ms,
    max_ms: stats.max_ms,
  }));
}

function extractTierMix(
  telemetry: TelemetryMetrics
): Array<{ tier: string; value: number; pct: number }> {
  const source =
    telemetry.tier_mix ?? telemetry.tier_distribution ?? telemetry.tier_counts ?? {};
  const entries = Object.entries(source).filter(
    ([, v]) => typeof v === "number" && v > 0
  );
  const total = entries.reduce((acc, [, v]) => acc + v, 0);
  if (total <= 0) return [];
  return entries.map(([tier, value]) => ({
    tier,
    value,
    pct: (value / total) * 100,
  }));
}

function mixSegmentClass(tier: string): string {
  if (
    tier === "input_checks" ||
    tier === "tier1_fast" ||
    tier === "tier2_frontier" ||
    tier === "degraded_local"
  ) {
    return `mix-seg-${tier}`;
  }
  return "mix-seg-other";
}

function collectAssumptions(telemetry: TelemetryMetrics): string[] {
  const out: string[] = [];
  const ueAssumptions = telemetry.unit_economics?.assumptions;
  if (Array.isArray(ueAssumptions)) {
    for (const item of ueAssumptions) {
      out.push(
        String(item).replace(/\[ASSUMPTION\]/gi, "[Assumption]")
      );
    }
  } else if (ueAssumptions && typeof ueAssumptions === "object") {
    for (const [k, v] of Object.entries(ueAssumptions)) {
      out.push(`[Assumption] ${k}: ${String(v)}`);
    }
  }
  if (telemetry.assumptions && typeof telemetry.assumptions === "object") {
    for (const [k, v] of Object.entries(telemetry.assumptions)) {
      const line = `[Assumption] ${k}: ${String(v)}`;
      if (!out.includes(line)) out.push(line);
    }
  }
  return out;
}

export function TelemetryPanel({ telemetry }: TelemetryPanelProps) {
  if (!telemetry) {
    return (
      <div className="empty-state">
        Telemetry metrics are unavailable. Verify the backend is reachable at /api/v1/telemetry
      </div>
    );
  }

  const baselineCost =
    telemetry.baseline_cost_inr ??
    telemetry.brute_force_baseline_inr ??
    telemetry.avg_brute_force_baseline_inr ??
    (typeof telemetry.unit_economics?.brute_force_baseline_inr === "number"
      ? telemetry.unit_economics.brute_force_baseline_inr
      : undefined);

  const tierMix = extractTierMix(telemetry);
  const stageStats = normalizeStageStats(
    telemetry.stage_latencies ?? telemetry.per_stage_latency
  );
  const servedModels = Object.entries(telemetry.served_models ?? {}).sort(
    (a, b) => b[1] - a[1]
  );

  const ue = telemetry.unit_economics;
  const assumptions = collectAssumptions(telemetry);

  const dailyTasks = ue?.daily_tasks ?? 1_000_000;
  const routedDailyCost =
    ue?.routed_daily_cost_inr ?? telemetry.avg_cost_inr * dailyTasks;
  const baselineDailyCost =
    ue?.baseline_daily_cost_inr ??
    (typeof baselineCost === "number" ? baselineCost * dailyTasks : undefined);
  const dailySavings =
    ue?.daily_savings_inr ??
    (typeof baselineDailyCost === "number"
      ? baselineDailyCost - routedDailyCost
      : undefined);
  const monthlySavings =
    ue?.monthly_savings_inr ??
    (typeof dailySavings === "number" ? dailySavings * 30 : undefined);
  const annualSavings =
    ue?.annual_savings_inr ??
    (typeof dailySavings === "number" ? dailySavings * 365 : undefined);

  return (
    <div className="stack-lg">
      {/* Model tier mix */}
      <div className="sub-block">
        <div className="sub-head">
          <span className="sub-title">Model tier mix</span>
          <span className="panel-meta">
            {telemetry.total_turns} turns
            {typeof telemetry.measured_cost_turns === "number"
              ? ` · ${telemetry.measured_cost_turns} measured`
              : ""}
          </span>
        </div>

        {tierMix.length === 0 ? (
          <div className="empty-state">No tier routing data recorded yet</div>
        ) : (
          <div>
            <div className="mix-bar" role="img" aria-label="Model tier distribution">
              {tierMix.map((item) => (
                <div
                  key={item.tier}
                  className={mixSegmentClass(item.tier)}
                  style={{ width: `${item.pct}%` }}
                  title={`${tierDisplayLabel(item.tier)}: ${item.pct.toFixed(1)}%`}
                />
              ))}
            </div>
            <div className="mix-legend">
              {tierMix.map((item) => (
                <span key={item.tier} className="legend-item">
                  <span className={`legend-swatch ${mixSegmentClass(item.tier)}`} />
                  <span>{tierDisplayLabel(item.tier)}</span>
                  <span className="mono text-primary">
                    {item.value} ({item.pct.toFixed(0)}%)
                  </span>
                </span>
              ))}
            </div>
          </div>
        )}
      </div>

      {/* Served models breakdown */}
      <div className="sub-block">
        <div className="sub-head">
          <span className="sub-title">Served models</span>
          {telemetry.last_provider ? (
            <span className="panel-meta">Last provider {telemetry.last_provider}</span>
          ) : null}
        </div>

        {servedModels.length === 0 ? (
          <div className="empty-state">
            No served-model breakdown reported yet. Send a turn to record model routing
          </div>
        ) : (
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Model id</th>
                  <th className="num">Turns</th>
                  <th className="num">Share</th>
                </tr>
              </thead>
              <tbody>
                {servedModels.map(([model, count]) => {
                  const totalServed = servedModels.reduce((acc, [, v]) => acc + v, 0);
                  const pct = totalServed > 0 ? (count / totalServed) * 100 : 0;
                  return (
                    <tr key={model}>
                      <td className="cell-mono cell-primary">{model}</td>
                      <td className="num">{count}</td>
                      <td className="num">{pct.toFixed(0)}%</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* Per-stage latency */}
      <div className="sub-block">
        <div className="sub-head">
          <span className="sub-title">Per-stage latency</span>
        </div>

        {stageStats.length === 0 ? (
          <div className="empty-state">No stage latency stats recorded yet</div>
        ) : (
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Stage</th>
                  <th className="num">Count</th>
                  <th className="num">p50</th>
                  <th className="num">p95</th>
                </tr>
              </thead>
              <tbody>
                {stageStats.map((row) => (
                  <tr key={row.stage}>
                    <td className="cell-mono cell-primary">{row.stage}</td>
                    <td className="num">{row.count ?? "—"}</td>
                    <td className="num">{formatMs(row.p50_ms)}</td>
                    <td className="num">{formatMs(row.p95_ms)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* 1M daily tasks P&L projection */}
      <div className="sub-block">
        <div className="sub-head">
          <span className="sub-title">
            Unit economics · {dailyTasks.toLocaleString("en-IN")} daily tasks
          </span>
          <span className="tag tag-amber">[Assumption]</span>
        </div>

        <div className="table-wrap">
          <table className="data-table">
            <thead>
              <tr>
                <th>Metric</th>
                <th className="num">Projected</th>
                <th>Basis</th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td className="cell-primary">Per-task average</td>
                <td className="num">{formatInr(telemetry.avg_cost_inr)}</td>
                <td className="text-muted">
                  Baseline {formatInr(baselineCost)}
                </td>
              </tr>
              <tr>
                <td>Brute-force daily cost</td>
                <td className="num">{formatInrLarge(baselineDailyCost)}</td>
                <td className="text-muted">[Assumption] 4.2k in / 450 out</td>
              </tr>
              <tr>
                <td>Routed daily cost</td>
                <td className="num">{formatInrLarge(routedDailyCost)}</td>
                <td className="text-muted">[Assumption] Observed avg × scale</td>
              </tr>
              <tr>
                <td className="cell-primary">Daily savings</td>
                <td className="num text-positive">{formatInrLarge(dailySavings)}</td>
                <td className="text-muted">vs brute-force baseline</td>
              </tr>
              <tr>
                <td>Monthly savings (30d)</td>
                <td className="num text-positive">{formatInrLarge(monthlySavings)}</td>
                <td className="text-muted">[Assumption] Flat run-rate</td>
              </tr>
              <tr>
                <td>Annual savings (365d)</td>
                <td className="num text-positive">{formatInrLarge(annualSavings)}</td>
                <td className="text-muted">[Assumption] Flat run-rate</td>
              </tr>
            </tbody>
          </table>
        </div>

        {assumptions.length > 0 ? (
          <ul className="assumption-list">
            {assumptions.map((line, i) => (
              <li key={i}>
                {line.toLowerCase().includes("[assumption]")
                  ? line
                  : `[Assumption] ${line}`}
              </li>
            ))}
          </ul>
        ) : null}
      </div>
    </div>
  );
}
