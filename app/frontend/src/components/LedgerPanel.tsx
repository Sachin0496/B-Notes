import type { LedgerEntry } from "../types";
import { formatShortTime } from "./format";

interface LedgerPanelProps {
  ledger: LedgerEntry[];
}

export function LedgerPanel({ ledger }: LedgerPanelProps) {
  if (ledger.length === 0) {
    return (
      <div className="empty-state">
        No notes saved for this meeting yet.
      </div>
    );
  }

  return (
    <div className="stack-lg">
      <div className="toolbar-row" style={{ marginBottom: 0 }}>
        <span className="text-secondary" style={{ fontSize: 13 }}>
          Saved notes ({ledger.length})
        </span>
        <span className="panel-meta">Only verified and approved versions appear here.</span>
      </div>

      <div className="table-wrap">
        <table className="data-table">
          <thead>
            <tr>
              <th>Action</th>
              <th>Target</th>
              <th>Meeting notes</th>
              <th>Gate</th>
              <th className="num">Time</th>
            </tr>
          </thead>
          <tbody>
            {ledger.map((entry, idx) => {
              const key = entry.entry_id ?? entry.id ?? `${entry.action_type}-${idx}`;
              const diff =
                entry.dry_run_diff ||
                (entry.payload ? JSON.stringify(entry.payload) : "—");
              return (
                <tr key={key}>
                  <td>
                    <span className="tag tag-muted cell-mono">{entry.action_type}</span>
                  </td>
                  <td className="cell-primary cell-mono">{entry.target_entity}</td>
                  <td>
                    <div
                      className="cell-mono text-secondary"
                      style={{
                        maxWidth: 280,
                        whiteSpace: "pre-wrap",
                        wordBreak: "break-word",
                      }}
                    >
                      <details>
                        <summary style={{ cursor: "pointer" }}>{diff}</summary>
                        {String(entry.payload?.markdown ?? "")}
                      </details>
                    </div>
                  </td>
                  <td>
                    <span className={`tag ${entry.approval_id ? "tag-amber" : "tag-positive"}`}>
                      {entry.approval_id ? "HITL approved" : entry.status ?? "Committed"}
                    </span>
                  </td>
                  <td className="num text-muted">
                    {formatShortTime(entry.created_at ?? entry.timestamp)}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </div>
  );
}
