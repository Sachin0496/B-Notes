import type {
  ApiErrorBody,
  ApprovalDecisionRequest,
  ApprovalDecisionResponse,
  ApprovalPacket,
  EvalReport,
  FlagFailureRequest,
  FlagFailureResponse,
  GraphSnapshot,
  HealthData,
  LedgerEntry,
  ModeToggleRequest,
  ModeToggleResponse,
  Scenario,
  TelemetryMetrics,
  TurnRequest,
  TurnResponse,
} from "./types";

export class ApiClientError extends Error {
  public readonly code: string;
  public readonly status: number;
  public readonly details?: unknown;

  constructor(code: string, message: string, status = 500, details?: unknown) {
    super(message);
    this.name = "ApiClientError";
    this.code = code;
    this.status = status;
    this.details = details;
  }
}

interface Envelope<T> {
  data?: T;
  error?: ApiErrorBody;
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  let response: Response;
  try {
    response = await fetch(path, {
      headers: {
        "Content-Type": "application/json",
        ...(init?.headers ?? {}),
      },
      ...init,
    });
  } catch (err) {
    const message =
      err instanceof Error ? err.message : "Network connection to backend failed";
    throw new ApiClientError("network_error", message, 0);
  }

  let parsed: Envelope<T> | null = null;
  const text = await response.text();
  if (text) {
    try {
      parsed = JSON.parse(text) as Envelope<T>;
    } catch {
      throw new ApiClientError(
        "invalid_json",
        `Backend returned non-JSON response (HTTP ${response.status})`,
        response.status
      );
    }
  }

  if (!response.ok || parsed?.error) {
    const errBody = parsed?.error;
    throw new ApiClientError(
      errBody?.code ?? `http_${response.status}`,
      errBody?.message ?? `Request failed with HTTP ${response.status}`,
      response.status,
      errBody?.details
    );
  }

  if (!parsed || !("data" in parsed)) {
    throw new ApiClientError(
      "malformed_response",
      "Backend response missing expected 'data' envelope",
      response.status
    );
  }

  return parsed.data as T;
}

export const api = {
  getHealth(): Promise<HealthData> {
    return request<HealthData>("/api/v1/health");
  },

  getScenarios(): Promise<Scenario[]> {
    return request<Scenario[]>("/api/v1/scenarios");
  },

  submitTurn(body: TurnRequest): Promise<TurnResponse> {
    return request<TurnResponse>("/api/v1/turns", {
      method: "POST",
      body: JSON.stringify(body),
    });
  },

  getGraph(sessionId: string): Promise<GraphSnapshot> {
    return request<GraphSnapshot>(
      `/api/v1/graph?session_id=${encodeURIComponent(sessionId)}`
    );
  },

  getApprovals(sessionId: string): Promise<ApprovalPacket[]> {
    return request<ApprovalPacket[]>(
      `/api/v1/approvals?session_id=${encodeURIComponent(sessionId)}`
    );
  },

  decideApproval(
    approvalId: string,
    body: ApprovalDecisionRequest
  ): Promise<ApprovalDecisionResponse> {
    return request<ApprovalDecisionResponse>(
      `/api/v1/approvals/${encodeURIComponent(approvalId)}/decision`,
      {
        method: "POST",
        body: JSON.stringify(body),
      }
    );
  },

  getLedger(sessionId: string): Promise<LedgerEntry[]> {
    return request<LedgerEntry[]>(
      `/api/v1/ledger?session_id=${encodeURIComponent(sessionId)}`
    );
  },

  getTelemetry(): Promise<TelemetryMetrics> {
    return request<TelemetryMetrics>("/api/v1/telemetry");
  },

  getLatestEval(): Promise<EvalReport | null> {
    return request<EvalReport | null>("/api/v1/evals/latest");
  },

  runEvals(): Promise<EvalReport> {
    return request<EvalReport>("/api/v1/evals/run", {
      method: "POST",
      body: JSON.stringify({}),
    });
  },

  flagFailure(body: FlagFailureRequest): Promise<FlagFailureResponse> {
    return request<FlagFailureResponse>("/api/v1/failures/flag", {
      method: "POST",
      body: JSON.stringify(body),
    });
  },

  toggleModes(body: ModeToggleRequest): Promise<ModeToggleResponse> {
    return request<ModeToggleResponse>("/api/v1/modes", {
      method: "POST",
      body: JSON.stringify(body),
    });
  },
};
