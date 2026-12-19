import { useMemo, useState } from "react";
import type { GraphSnapshot } from "../types";
import {
  formatShortTime,
  getEdgeProvenance,
  getEdgeSourceId,
  getEdgeStatus,
  getEdgeTargetId,
  getGraphEdgeCounts,
  getNodeId,
  getNodeType,
} from "./format";

interface GraphInspectorProps {
  graph: GraphSnapshot | null;
}

type EdgeFilter = "ALL" | "ACTIVE" | "SUPERSEDED";

export function GraphInspector({ graph }: GraphInspectorProps) {
  const [filter, setFilter] = useState<EdgeFilter>("ALL");

  const nodes = graph?.nodes ?? [];
  const edges = graph?.edges ?? [];

  const nodeLabelMap = useMemo(() => {
    const map = new Map<string, string>();
    for (const node of nodes) {
      map.set(getNodeId(node), node.label);
    }
    return map;
  }, [nodes]);

  const counts = useMemo(() => getGraphEdgeCounts(edges), [edges]);

  const filteredEdges = useMemo(() => {
    if (filter === "ALL") return edges;
    return edges.filter((edge) => getEdgeStatus(edge) === filter);
  }, [edges, filter]);

  if (!graph || (nodes.length === 0 && edges.length === 0)) {
    return (
      <div className="empty-state">
        Save a meeting note to see the session and its versions.
      </div>
    );
  }

  return (
    <div className="stack-lg">
      <div className="toolbar-row" style={{ marginBottom: 0 }}>
        <div className="row-gap">
          <span className="tag tag-muted mono">{nodes.length} nodes</span>
          <span className="tag tag-positive mono">{counts.active} active</span>
          <span className="tag tag-amber mono">{counts.superseded} superseded</span>
        </div>

        <div className="filter-pills" role="tablist" aria-label="Edge status filter">
          {(
            [
              { id: "ALL", label: "All" },
              { id: "ACTIVE", label: "Active" },
              { id: "SUPERSEDED", label: "Superseded" },
            ] as const
          ).map((option) => (
            <button
              key={option.id}
              type="button"
              role="tab"
              aria-selected={filter === option.id}
              className={`filter-pill ${filter === option.id ? "active" : ""}`}
              onClick={() => setFilter(option.id)}
            >
              {option.label}
            </button>
          ))}
        </div>
      </div>

      <div className="sub-block">
        <div className="sub-head">
          <span className="sub-title">Edges ({filteredEdges.length})</span>
          <span className="panel-meta">{graph.session_id}</span>
        </div>

        {filteredEdges.length === 0 ? (
          <div className="empty-state">No edges match this filter</div>
        ) : (
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Source to target</th>
                  <th>Provenance</th>
                  <th className="num">Conf</th>
                  <th>Status</th>
                  <th className="num">Time</th>
                </tr>
              </thead>
              <tbody>
                {filteredEdges.map((edge, idx) => {
                  const status = getEdgeStatus(edge);
                  const srcId = getEdgeSourceId(edge);
                  const tgtId = getEdgeTargetId(edge);
                  const srcLabel = nodeLabelMap.get(srcId) ?? srcId;
                  const tgtLabel = nodeLabelMap.get(tgtId) ?? tgtId;
                  const provenance = getEdgeProvenance(edge);
                  const confPct =
                    typeof edge.confidence === "number"
                      ? `${Math.round(edge.confidence * 100)}%`
                      : "—";
                  const key =
                    edge.edge_id ?? edge.id ?? `${srcId}-${edge.relation}-${tgtId}-${idx}`;

                  return (
                    <tr
                      key={key}
                      className={status === "SUPERSEDED" ? "row-superseded" : undefined}
                    >
                      <td>
                        <div className="cell-primary">
                          {srcLabel} → {tgtLabel}
                        </div>
                        <div className="text-muted cell-mono" style={{ fontSize: 12 }}>
                          {edge.relation}
                          {edge.slot_key ? ` · slot ${edge.slot_key}` : ""}
                          {edge.superseded_by ? ` · replaced by ${edge.superseded_by}` : ""}
                        </div>
                      </td>
                      <td className="cell-mono">{provenance}</td>
                      <td className="num">{confPct}</td>
                      <td>
                        <span
                          className={`tag ${
                            status === "SUPERSEDED" ? "tag-amber" : "tag-positive"
                          }`}
                        >
                          {status === "SUPERSEDED" ? "Superseded" : "Active"}
                        </span>
                      </td>
                      <td className="num text-muted">
                        {formatShortTime(edge.timestamp ?? edge.created_at)}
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
          <span className="sub-title">Nodes ({nodes.length})</span>
        </div>

        <div className="table-wrap">
          <table className="data-table">
            <thead>
              <tr>
                <th>Label</th>
                <th>Type</th>
                <th>Properties</th>
                <th className="num">Node id</th>
              </tr>
            </thead>
            <tbody>
              {nodes.map((node, idx) => {
                const id = getNodeId(node);
                const propEntries = Object.entries(node.properties ?? {}).slice(0, 4);
                return (
                  <tr key={`${id}-${idx}`}>
                    <td className="cell-primary">{node.label}</td>
                    <td className="cell-mono">{getNodeType(node)}</td>
                    <td className="cell-mono text-muted">
                      {propEntries.length === 0
                        ? "—"
                        : propEntries
                            .map(
                              ([k, v]) =>
                                `${k}=${typeof v === "string" ? v : JSON.stringify(v)}`
                            )
                            .join(" · ")}
                    </td>
                    <td className="num text-muted">{id}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      </div>
    </div>
  );
}
