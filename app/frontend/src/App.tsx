import { useCallback, useEffect, useMemo, useState } from "react";
import { RotateCcw, X } from "lucide-react";
import { ApiClientError, api } from "./api";
import { MeetingPane } from "./components/MeetingPane";
import {
  InspectorDrawer,
  type MonitorTab,
} from "./components/InspectorDrawer";
import {
  formatInr,
  formatMs,
  getGraphEdgeCounts,
} from "./components/format";
import type {
  ApprovalPacket,
  MeetingInput,
  EvalReport,
  FlagFailureRequest,
  GraphSnapshot,
  HardwareTelemetry,
  HealthData,
  LedgerEntry,
  Scenario,
  TelemetryMetrics,
  TurnResponse,
} from "./types";

interface BannerError {
  code: string;
  message: string;
}

const DEFAULT_HARDWARE: HardwareTelemetry = {
  battery_pct: 82,
  thermal_c: 34,
  hinge_open: true,
  offline_mode: false,
};

function makeSessionId(): string {
  return `demo-${Date.now().toString(36).slice(-5)}`;
}

function toBannerError(err: unknown): BannerError {
  if (err instanceof ApiClientError) {
    return { code: err.code, message: err.message };
  }
  if (err instanceof Error) {
    return { code: "client_error", message: err.message };
  }
  return { code: "unknown_error", message: "Unexpected error occurred" };
}

function formatProviderName(provider: string): string {
  if (provider === "openai") return "OpenAI";
  return provider.charAt(0).toUpperCase() + provider.slice(1);
}

export function App() {
  const [sessionId, setSessionId] = useState<string>("demo-session-1");
  const [hardwareState, setHardwareState] =
    useState<HardwareTelemetry>(DEFAULT_HARDWARE);
  const [health, setHealth] = useState<HealthData | null>(null);
  const [backendOffline, setBackendOffline] = useState(false);
  const [scenarios, setScenarios] = useState<Scenario[]>([]);
  const [simulate429, setSimulate429] = useState(false);
  const [cautiousMode, setCautiousMode] = useState(false);

  const [turns, setTurns] = useState<TurnResponse[]>([]);
  const [selectedTraceId, setSelectedTraceId] = useState<string | null>(null);
  const [graph, setGraph] = useState<GraphSnapshot | null>(null);
  const [approvals, setApprovals] = useState<ApprovalPacket[]>([]);
  const [ledger, setLedger] = useState<LedgerEntry[]>([]);
  const [telemetry, setTelemetry] = useState<TelemetryMetrics | null>(null);
  const [evalReport, setEvalReport] = useState<EvalReport | null>(null);
  const [totalEvalCases, setTotalEvalCases] = useState<number>(0);

  const [activeTab, setActiveTab] = useState<MonitorTab>("overview");
  const [submitting, setSubmitting] = useState(false);
  const [refreshing, setRefreshing] = useState(false);
  const [runningEval, setRunningEval] = useState(false);

  const [errorBanner, setErrorBanner] = useState<BannerError | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const refreshSessionState = useCallback(async (sid: string) => {
    const [graphRes, approvalsRes, ledgerRes, telemetryRes] =
      await Promise.allSettled([
        api.getGraph(sid),
        api.getApprovals(sid),
        api.getLedger(sid),
        api.getTelemetry(),
      ]);

    if (graphRes.status === "fulfilled") setGraph(graphRes.value);
    if (approvalsRes.status === "fulfilled") setApprovals(approvalsRes.value);
    if (ledgerRes.status === "fulfilled") setLedger(ledgerRes.value);
    if (telemetryRes.status === "fulfilled") {
      setTelemetry(telemetryRes.value);
      if (typeof telemetryRes.value.cautious_mode === "boolean") {
        setCautiousMode(telemetryRes.value.cautious_mode);
      }
    }

    const allRejected = [graphRes, approvalsRes, ledgerRes, telemetryRes].every(
      (r) => r.status === "rejected"
    );
    if (allRejected) {
      setBackendOffline(true);
    } else {
      setBackendOffline(false);
    }

    const firstFailure = [graphRes, approvalsRes, ledgerRes, telemetryRes].find(
      (r) => r.status === "rejected"
    );
    if (firstFailure && firstFailure.status === "rejected") {
      setErrorBanner(toBannerError(firstFailure.reason));
    }
  }, []);

  const bootstrap = useCallback(
    async (sid: string) => {
      setRefreshing(true);
      try {
        const [healthRes, scenariosRes, evalRes] = await Promise.allSettled([
          api.getHealth(),
          api.getScenarios(),
          api.getLatestEval(),
        ]);

        if (healthRes.status === "fulfilled") {
          setBackendOffline(false);
          setHealth(healthRes.value);
          setCautiousMode(healthRes.value.cautious_mode);
          setSimulate429(healthRes.value.simulate_429_offline);
          setTotalEvalCases(healthRes.value.total_eval_cases);
        } else {
          setBackendOffline(true);
          setErrorBanner(toBannerError(healthRes.reason));
        }

        if (scenariosRes.status === "fulfilled") {
          setScenarios(scenariosRes.value);
        }

        if (evalRes.status === "fulfilled" && evalRes.value) {
          setEvalReport(evalRes.value);
        }

        await refreshSessionState(sid);
      } finally {
        setRefreshing(false);
      }
    },
    [refreshSessionState]
  );

  useEffect(() => {
    void bootstrap(sessionId);
  }, [bootstrap, sessionId]);

  const handleResetSession = () => {
    const nextSid = makeSessionId();
    setTurns([]);
    setSelectedTraceId(null);
    setGraph(null);
    setApprovals([]);
    setLedger([]);
    setErrorBanner(null);
    setNotice(`Started session ${nextSid}`);
    setSessionId(nextSid);
  };

  const handleToggleSimulate429 = () => {
    const nextVal = !simulate429;
    setSimulate429(nextVal);
    setHardwareState((prev) => ({ ...prev, offline_mode: nextVal }));
    void api
      .toggleModes({ simulate_429_offline: nextVal })
      .then((res) => {
        setSimulate429(res.simulate_429_offline);
        setCautiousMode(res.cautious_mode);
      })
      .catch((err: unknown) => {
        setSimulate429(!nextVal);
        setErrorBanner(toBannerError(err));
      });
  };

  const handleToggleCautiousMode = () => {
    const nextVal = !cautiousMode;
    setCautiousMode(nextVal);
    void api
      .toggleModes({ cautious_mode: nextVal })
      .then((res) => {
        setCautiousMode(res.cautious_mode);
        setSimulate429(res.simulate_429_offline);
      })
      .catch((err: unknown) => {
        setCautiousMode(!nextVal);
        setErrorBanner(toBannerError(err));
      });
  };

  const handleSendTurn = async (payload: MeetingInput) => {
    setSubmitting(true);
    setErrorBanner(null);
    setNotice(null);
    try {
      const mergedHardware: HardwareTelemetry = {
        ...hardwareState,
        ...(payload.hardware_state ?? {}),
        offline_mode:
          payload.hardware_state?.offline_mode ??
          (simulate429 || hardwareState.offline_mode),
      };

      const res = await api.submitTurn({
        session_id: sessionId,
        user_id: "demo-user",
        domain_pack: "meeting_notes",
        transcript: payload.transcript,
        source_mode: payload.source_mode,
        hardware_state: mergedHardware,
      });

      setBackendOffline(false);
      setTurns((prev) => [res, ...prev.slice(0, 29)]);
      setSelectedTraceId(res.trace_id);
      setCautiousMode(res.cautious_mode);
      await refreshSessionState(sessionId);
    } catch (err) {
      setErrorBanner(toBannerError(err));
    } finally {
      setSubmitting(false);
    }
  };

  const handleDecideApproval = async (
    approvalId: string,
    decision: "APPROVE" | "REJECT"
  ) => {
    setErrorBanner(null);
    try {
      const res = await api.decideApproval(approvalId, {
        decision,
      });
      setNotice(`Approval ${res.approval_id} marked ${res.status.toLowerCase()}`);
      await refreshSessionState(sessionId);
    } catch (err) {
      setErrorBanner(toBannerError(err));
    }
  };

  const handleFlagFailure = async (payload: FlagFailureRequest) => {
    setErrorBanner(null);
    try {
      const res = await api.flagFailure(payload);
      setCautiousMode(res.cautious_mode);
      setTotalEvalCases(res.total_eval_cases);
      setNotice(
        `Saved regression case ${res.captured_case_id} (${res.total_eval_cases} total cases)`
      );
      await refreshSessionState(sessionId);
    } catch (err) {
      setErrorBanner(toBannerError(err));
    }
  };

  const handleRunEvals = async () => {
    setRunningEval(true);
    setErrorBanner(null);
    try {
      const report = await api.runEvals();
      setEvalReport(report);
      setTotalEvalCases(report.total_cases);
      setNotice(
        `Eval finished: ${report.passed_cases}/${report.total_cases} passed`
      );
    } catch (err) {
      setErrorBanner(toBannerError(err));
    } finally {
      setRunningEval(false);
    }
  };

  const handleRefreshMonitor = () => {
    setRefreshing(true);
    void refreshSessionState(sessionId).finally(() => setRefreshing(false));
  };

  const latestTurn = turns[0] ?? null;

  const statusMeta = useMemo(() => {
    if (backendOffline || simulate429) {
      return {
        dotClass: "offline",
        label: backendOffline ? "Backend offline" : "Local processing",
      };
    }
    if (!health) {
      return { dotClass: "cautious", label: "Connecting" };
    }
    if (health.active_provider === "local") {
      return {
        dotClass: "cautious",
        label: cautiousMode ? "Local processing · cautious" : "Local processing",
      };
    }
    const providerLabel = formatProviderName(health.active_provider);
    const modelPart = cautiousMode
      ? "cautious"
      : health.model_configured
      ? health.model_configured.split("/").pop() ?? health.model_configured
      : "auto";
    return {
      dotClass: cautiousMode ? "cautious" : "live",
      label: `Cloud · ${providerLabel} · ${modelPart}`,
    };
  }, [backendOffline, simulate429, health, cautiousMode]);

  // Derived KPI metrics
  const p95Limit = health?.track_limits?.max_latency_ms ?? 3500;
  const p95Val = telemetry?.p95_latency_ms ?? telemetry?.p95_ms ?? evalReport?.p95_latency_ms;
  const p95Tone =
    typeof p95Val !== "number"
      ? ""
      : p95Val <= p95Limit
      ? ""
      : "negative";

  const avgCost = telemetry?.avg_cost_inr ?? evalReport?.avg_cost_inr ?? 0;
  const baselineCost =
    telemetry?.baseline_cost_inr ??
    telemetry?.avg_brute_force_baseline_inr ??
    telemetry?.brute_force_baseline_inr ??
    (typeof telemetry?.unit_economics?.brute_force_baseline_inr === "number"
      ? telemetry.unit_economics.brute_force_baseline_inr
      : 0.416);
  const savingsPctRaw =
    telemetry?.savings_vs_baseline_pct ??
    telemetry?.savings_pct ??
    (baselineCost > 0 ? ((baselineCost - avgCost) / baselineCost) * 100 : 0);
  const costSourceBadge =
    telemetry && (telemetry.measured_cost_turns ?? 0) > 0
      ? "measured"
      : "est";

  const evalPassPct = evalReport
    ? evalReport.pass_rate <= 1
      ? evalReport.pass_rate * 100
      : evalReport.pass_rate
    : null;
  const evalTargetPct =
    typeof health?.track_limits?.min_accuracy === "number"
      ? Math.round(
          health.track_limits.min_accuracy <= 1
            ? health.track_limits.min_accuracy * 100
            : health.track_limits.min_accuracy
        )
      : 85;
  const evalTone =
    evalPassPct === null
      ? ""
      : evalPassPct >= evalTargetPct
      ? "positive"
      : evalPassPct >= 70
      ? "accent"
      : "negative";

  const pendingApprovalsCount = approvals.filter((a) => a.status === "PENDING").length;
  const edgeCounts = useMemo(
    () => getGraphEdgeCounts(graph?.edges ?? []),
    [graph]
  );

  return (
    <div className="app-shell">
      {/* Top Instrument Bar */}
      <header className="topbar">
        <div className="topbar-inner">
          <div className="topbar-left">
            <span className="brand-wordmark">B-Notes</span>
            <span
              className={`status-dot ${statusMeta.dotClass}`}
              aria-hidden="true"
            />
            <span className="mode-readout">{statusMeta.label}</span>
          </div>

          <div className="topbar-right">
            <button
              type="button"
              className={`toggle-btn ${simulate429 ? "active-negative" : ""}`}
              aria-pressed={simulate429}
              onClick={handleToggleSimulate429}
            >
              Simulate offline
            </button>
            <button
              type="button"
              className={`toggle-btn ${cautiousMode ? "active" : ""}`}
              aria-pressed={cautiousMode}
              onClick={handleToggleCautiousMode}
            >
              Cautious
            </button>
            <button
              type="button"
              className="btn btn-secondary btn-sm"
              onClick={handleResetSession}
              disabled={submitting}
            >
              <RotateCcw size={16} strokeWidth={1.5} />
              New meeting
            </button>
          </div>
        </div>
      </header>

      {/* Quiet, dismissible notices */}
      {errorBanner || notice ? (
        <div className="notice-stack">
          {errorBanner ? (
            <div className="top-notice error" role="alert">
              <div className="top-notice-left">
                <span className="top-notice-code">{errorBanner.code}</span>
                <span className="top-notice-msg">{errorBanner.message}</span>
              </div>
              <button
                type="button"
                className="btn btn-ghost btn-sm"
                onClick={() => setErrorBanner(null)}
                aria-label="Dismiss error"
              >
                <X size={16} strokeWidth={1.5} />
              </button>
            </div>
          ) : null}

          {notice ? (
            <div className="top-notice amber" role="status">
              <span className="mono">{notice}</span>
              <button
                type="button"
                className="btn btn-ghost btn-sm"
                onClick={() => setNotice(null)}
                aria-label="Dismiss notice"
              >
                <X size={16} strokeWidth={1.5} />
              </button>
            </div>
          ) : null}
        </div>
      ) : null}

      <main className="page-main enter-fade">
        {/* KPI Strip: 4 equal-height compact stat cards, numbers + comparison only */}
        <section className="kpi-strip" aria-label="System metrics">
          <div className="kpi-card">
            <span className="kpi-label">Latency p95</span>
            <span className={`kpi-value ${p95Tone}`}>
              {typeof p95Val === "number" ? formatMs(p95Val) : "—"}
            </span>
            <span className="kpi-compare">
              Limit {p95Limit.toLocaleString("en-IN")} ms
            </span>
          </div>

          <div className="kpi-card">
            <span className="kpi-label">Avg cost per task</span>
            <span className="kpi-value">
              {telemetry || evalReport ? formatInr(avgCost) : "—"}
            </span>
            <span className="kpi-compare">
              {telemetry && telemetry.total_turns > 0
                ? `${Math.round(savingsPctRaw)}% saved vs ${formatInr(baselineCost)} baseline · ${costSourceBadge}`
                : `Baseline ${formatInr(baselineCost)} · ${costSourceBadge}`}
            </span>
          </div>

          <div className="kpi-card">
            <span className="kpi-label">Eval pass rate</span>
            <span className={`kpi-value ${evalTone}`}>
              {evalReport && evalPassPct !== null
                ? `${evalReport.passed_cases}/${evalReport.total_cases} · ${Math.round(evalPassPct)}%`
                : "—"}
            </span>
            <span className="kpi-compare">Target {evalTargetPct}%</span>
          </div>

          <div className="kpi-card">
            <span className="kpi-label">Safety and graph</span>
            <span
              className={`kpi-value ${pendingApprovalsCount > 0 ? "accent" : ""}`}
            >
              {pendingApprovalsCount} pending
            </span>
            <span className="kpi-compare">
              {edgeCounts.active} active · {edgeCounts.superseded} superseded
            </span>
          </div>
        </section>

        {/* Combined 2-Column Workspace */}
        <div className="workspace-grid">
          <MeetingPane
            key={sessionId}
            hardwareState={hardwareState}
            onHardwareChange={setHardwareState}
            scenarios={scenarios}
            latestTurn={latestTurn}
            approvals={approvals}
            submitting={submitting}
            onSendTurn={handleSendTurn}
            onDecideApproval={handleDecideApproval}
            onFlagFailure={handleFlagFailure}
          />

          <InspectorDrawer
            activeTab={activeTab}
            onTabChange={setActiveTab}
            onRefresh={handleRefreshMonitor}
            refreshing={refreshing}
            graph={graph}
            ledger={ledger}
            turns={turns}
            selectedTraceId={selectedTraceId}
            onSelectTrace={setSelectedTraceId}
            telemetry={telemetry}
            evalReport={evalReport}
            totalEvalCases={totalEvalCases}
            runningEval={runningEval}
            onRunEvals={() => void handleRunEvals()}
          />
        </div>
      </main>
    </div>
  );
}
