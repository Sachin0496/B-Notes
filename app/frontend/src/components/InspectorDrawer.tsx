import { RefreshCw } from "lucide-react";
import type {
  EvalReport,
  GraphSnapshot,
  LedgerEntry,
  TelemetryMetrics,
  TurnResponse,
} from "../types";
import { EvalScorePanel } from "./EvalScorePanel";
import { GraphInspector } from "./GraphInspector";
import { LedgerPanel } from "./LedgerPanel";
import { OverviewPanel } from "./OverviewPanel";
import { TelemetryPanel } from "./TelemetryPanel";
import { TraceTimeline } from "./TraceTimeline";

export type MonitorTab = "overview" | "graph" | "economics" | "evals" | "ledger";

interface InspectorDrawerProps {
  activeTab: MonitorTab;
  onTabChange: (tab: MonitorTab) => void;
  onRefresh: () => void;
  refreshing: boolean;
  graph: GraphSnapshot | null;
  ledger: LedgerEntry[];
  turns: TurnResponse[];
  selectedTraceId: string | null;
  onSelectTrace: (traceId: string) => void;
  telemetry: TelemetryMetrics | null;
  evalReport: EvalReport | null;
  totalEvalCases: number;
  runningEval: boolean;
  onRunEvals: () => void;
}

export function InspectorDrawer({
  activeTab,
  onTabChange,
  onRefresh,
  refreshing,
  graph,
  ledger,
  turns,
  selectedTraceId,
  onSelectTrace,
  telemetry,
  evalReport,
  totalEvalCases,
  runningEval,
  onRunEvals,
}: InspectorDrawerProps) {
  const edgeCount = graph?.edges.length ?? 0;
  const evalBadge = evalReport
    ? `${Math.round(
        evalReport.pass_rate <= 1
          ? evalReport.pass_rate * 100
          : evalReport.pass_rate
      )}%`
    : undefined;

  const tabs: Array<{ id: MonitorTab; label: string; meta?: string }> = [
    { id: "overview", label: "Overview" },
    {
      id: "graph",
      label: "Context graph",
      meta: edgeCount > 0 ? String(edgeCount) : undefined,
    },
    { id: "economics", label: "Unit economics" },
    { id: "evals", label: "Eval suite", meta: evalBadge },
    {
      id: "ledger",
      label: "Ledger",
      meta: ledger.length > 0 ? String(ledger.length) : undefined,
    },
  ];

  return (
    <div className="monitor-col" aria-label="Unified live monitor">
      {/* Hero Moment: Always-visible 8-stage pipeline waterfall */}
      <TraceTimeline
        turns={turns}
        selectedTraceId={selectedTraceId}
        onSelectTrace={onSelectTrace}
        recentServerTraces={telemetry?.recent_traces}
      />

      {/* Tabbed Live Monitor Views */}
      <section className="panel">
        <div
          className="row-between"
          style={{
            borderBottom: "1px solid var(--border)",
            paddingRight: 16,
            gap: 8,
            flexWrap: "nowrap",
          }}
        >
          <div
            className="monitor-tabs"
            role="tablist"
            aria-label="Monitor views"
            style={{ borderBottom: "none", flex: 1, minWidth: 0 }}
          >
            {tabs.map((tab) => (
              <button
                key={tab.id}
                type="button"
                role="tab"
                aria-selected={activeTab === tab.id}
                className={`monitor-tab ${activeTab === tab.id ? "active" : ""}`}
                onClick={() => onTabChange(tab.id)}
              >
                <span>{tab.label}</span>
                {tab.meta ? <span className="tab-meta">{tab.meta}</span> : null}
              </button>
            ))}
          </div>

          <button
            type="button"
            className="btn btn-ghost btn-sm"
            disabled={refreshing}
            onClick={onRefresh}
            aria-label="Refresh monitor data"
            title="Refresh monitor data"
          >
            <RefreshCw size={16} strokeWidth={1.5} />
          </button>
        </div>

        <div className="panel-body">
          {activeTab === "overview" ? (
            <OverviewPanel
              graph={graph}
              ledger={ledger}
              turns={turns}
              recentServerTraces={telemetry?.recent_traces}
              onSelectTrace={onSelectTrace}
              onSwitchTab={(tab) => onTabChange(tab)}
            />
          ) : null}

          {activeTab === "graph" ? <GraphInspector graph={graph} /> : null}

          {activeTab === "economics" ? (
            <TelemetryPanel telemetry={telemetry} />
          ) : null}

          {activeTab === "evals" ? (
            <EvalScorePanel
              report={evalReport}
              totalEvalCases={totalEvalCases}
              running={runningEval}
              onRunEvals={onRunEvals}
            />
          ) : null}

          {activeTab === "ledger" ? <LedgerPanel ledger={ledger} /> : null}
        </div>
      </section>
    </div>
  );
}
