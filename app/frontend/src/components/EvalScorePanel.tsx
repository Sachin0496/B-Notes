import { Play } from "lucide-react";
import type {
  EvalCategoryBreakdown,
  EvalReport,
  EvalTrackCheck,
} from "../types";
import { formatInr, formatMs } from "./format";

interface EvalScorePanelProps {
  report: EvalReport | null;
  totalEvalCases: number;
  running: boolean;
  onRunEvals: () => void;
}

function normalizeTrackChecks(report: EvalReport): EvalTrackCheck[] {
  const raw = report.track_checks;
  if (!raw) return [];
  if (Array.isArray(raw)) return raw;
  return Object.entries(raw).map(([name, val]) => ({
    name,
    passed: Boolean(val.passed),
    actual: val.actual ?? "—",
    limit: val.limit ?? "—",
  }));
}

function normalizeCategories(report: EvalReport): EvalCategoryBreakdown[] {
  const raw = report.category_breakdown;
  if (!raw) return [];
  if (Array.isArray(raw)) return raw;
  return Object.entries(raw).map(([category, val]) => ({
    category,
    total: val.total,
    passed: val.passed,
    pass_rate: val.pass_rate,
    avg_latency_ms: val.avg_latency_ms,
    avg_cost_inr: val.avg_cost_inr,
  }));
}

function formatRate(rate?: number): number {
  if (typeof rate !== "number" || Number.isNaN(rate)) return 0;
  return rate <= 1 ? rate * 100 : rate;
}

function prettyCheckName(name: string): string {
  const lower = name.toLowerCase();
  if (lower.includes("latency")) return "Latency p95";
  if (lower.includes("cost")) return "Avg cost";
  if (lower.includes("accuracy") || lower.includes("pass")) return "Accuracy";
  return name.replace(/_/g, " ");
}

function prettyCategory(category: string): string {
  const clean = category.replace(/_/g, " ").trim();
  if (!clean) return category;
  return clean.charAt(0).toUpperCase() + clean.slice(1);
}

export function EvalScorePanel({
  report,
  totalEvalCases,
  running,
  onRunEvals,
}: EvalScorePanelProps) {
  const labelCount = totalEvalCases || report?.total_cases || 0;

  return (
    <div className="stack-lg">
      <div className="toolbar-row" style={{ marginBottom: 0 }}>
        <div className="row-gap">
          <span className="text-secondary" style={{ fontSize: 13 }}>
            Suite · {labelCount} cases
          </span>
          {report?.regression_cases_count ? (
            <span className="tag tag-amber mono">
              +{report.regression_cases_count} regression
            </span>
          ) : null}
        </div>

        <button
          type="button"
          className="btn btn-secondary btn-sm"
          disabled={running}
          onClick={onRunEvals}
        >
          <Play size={16} strokeWidth={1.5} />
          {running ? "Running eval" : "Re-run eval"}
        </button>
      </div>

      {!report ? (
        <div className="empty-state">
          No evaluation report loaded yet. Run the suite to check latency, cost, and accuracy against track limits
        </div>
      ) : (
        (() => {
          const passPct = formatRate(report.pass_rate);
          const trackChecks = normalizeTrackChecks(report);
          const categories = normalizeCategories(report);
          const failedList =
            report.failures ??
            report.cases?.filter((c) => !c.passed) ??
            [];
          const fillClass =
            passPct >= 85 ? "" : passPct >= 70 ? "warn" : "fail";

          return (
            <>
              <div
                style={{
                  padding: 16,
                  borderRadius: 12,
                  backgroundColor: "var(--bg-deep)",
                  border: "1px solid var(--border)",
                }}
              >
                <div className="row-between">
                  <div>
                    <div className="kpi-label">Overall pass rate</div>
                    <div
                      className={`kpi-value ${
                        passPct >= 85
                          ? "positive"
                          : passPct >= 70
                          ? "accent"
                          : "negative"
                      }`}
                      style={{ marginTop: 4 }}
                    >
                      {passPct.toFixed(0)}%
                    </div>
                  </div>
                  <div className="row-gap">
                    <span className="tag tag-muted mono">
                      {report.passed_cases}/{report.total_cases} passed
                    </span>
                    {typeof report.p95_latency_ms === "number" ? (
                      <span className="tag tag-muted mono">
                        p95 {formatMs(report.p95_latency_ms)}
                      </span>
                    ) : null}
                    {typeof report.avg_cost_inr === "number" ? (
                      <span className="tag tag-muted mono">
                        {formatInr(report.avg_cost_inr)} avg
                      </span>
                    ) : null}
                  </div>
                </div>

                <div className="progress-track">
                  <div
                    className={`progress-fill ${fillClass}`}
                    style={{ width: `${Math.min(Math.max(passPct, 0), 100)}%` }}
                  />
                </div>
              </div>

              {trackChecks.length > 0 ? (
                <div className="sub-block">
                  <div className="sub-head">
                    <span className="sub-title">Track limit checks</span>
                    {typeof report.track_limits_passed === "boolean" ? (
                      <span
                        className={`tag ${
                          report.track_limits_passed ? "tag-positive" : "tag-negative"
                        }`}
                      >
                        {report.track_limits_passed ? "All passed" : "Limit failed"}
                      </span>
                    ) : null}
                  </div>
                  <div className="table-wrap">
                    <table className="data-table">
                      <thead>
                        <tr>
                          <th>Check</th>
                          <th className="num">Actual</th>
                          <th className="num">Limit</th>
                          <th className="num">Result</th>
                        </tr>
                      </thead>
                      <tbody>
                        {trackChecks.map((check) => (
                          <tr key={check.name}>
                            <td className="cell-primary">{prettyCheckName(check.name)}</td>
                            <td className="num">{String(check.actual)}</td>
                            <td className="num text-muted">{String(check.limit)}</td>
                            <td className="num">
                              <span
                                className={`tag ${
                                  check.passed ? "tag-positive" : "tag-negative"
                                }`}
                              >
                                {check.passed ? "Pass" : "Fail"}
                              </span>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </div>
              ) : null}

              {categories.length > 0 ? (
                <div className="sub-block">
                  <div className="sub-head">
                    <span className="sub-title">Category pass rate</span>
                  </div>
                  <div className="table-wrap">
                    <table className="data-table">
                      <thead>
                        <tr>
                          <th>Category</th>
                          <th className="num">Score</th>
                          <th className="num">Rate</th>
                          <th className="num">Avg ms</th>
                          <th className="num">Avg cost</th>
                        </tr>
                      </thead>
                      <tbody>
                        {categories.map((cat) => {
                          const catPct =
                            typeof cat.pass_rate === "number"
                              ? formatRate(cat.pass_rate)
                              : cat.total > 0
                              ? (cat.passed / cat.total) * 100
                              : 0;
                          return (
                            <tr key={cat.category}>
                              <td className="cell-primary">{prettyCategory(cat.category)}</td>
                              <td className="num">
                                {cat.passed}/{cat.total}
                              </td>
                              <td
                                className={`num ${
                                  catPct >= 85
                                    ? "text-positive"
                                    : catPct >= 70
                                    ? "text-amber"
                                    : "text-negative"
                                }`}
                              >
                                {catPct.toFixed(0)}%
                              </td>
                              <td className="num">{formatMs(cat.avg_latency_ms)}</td>
                              <td className="num">{formatInr(cat.avg_cost_inr)}</td>
                            </tr>
                          );
                        })}
                      </tbody>
                    </table>
                  </div>
                </div>
              ) : null}

              {failedList.length > 0 ? (
                <div className="sub-block">
                  <div className="sub-head">
                    <span className="sub-title text-negative">
                      Failed cases ({failedList.length})
                    </span>
                  </div>
                  <div className="table-wrap">
                    <table className="data-table">
                      <thead>
                        <tr>
                          <th>Case</th>
                          <th>Expected</th>
                          <th>Actual</th>
                          <th>Reason</th>
                        </tr>
                      </thead>
                      <tbody>
                        {failedList.map((f) => (
                          <tr key={f.case_id}>
                            <td className="cell-mono cell-primary">{f.case_id}</td>
                            <td className="cell-mono">{f.expected ?? "—"}</td>
                            <td className="cell-mono text-negative">{f.actual ?? "—"}</td>
                            <td className="text-muted">{f.reason ?? "—"}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </div>
              ) : null}
            </>
          );
        })()
      )}
    </div>
  );
}
