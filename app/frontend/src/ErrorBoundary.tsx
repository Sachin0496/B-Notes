import React from "react";
import { AlertTriangle, RefreshCw } from "lucide-react";

interface ErrorBoundaryProps {
  children: React.ReactNode;
}

interface ErrorBoundaryState {
  hasError: boolean;
  errorMessage: string;
}

export class ErrorBoundary extends React.Component<
  ErrorBoundaryProps,
  ErrorBoundaryState
> {
  constructor(props: ErrorBoundaryProps) {
    super(props);
    this.state = { hasError: false, errorMessage: "" };
  }

  static getDerivedStateFromError(error: Error): ErrorBoundaryState {
    return {
      hasError: true,
      errorMessage: error.message || "Unexpected rendering error",
    };
  }

  override componentDidCatch(error: Error, info: React.ErrorInfo): void {
    console.error("UI ErrorBoundary caught error:", error, info.componentStack);
  }

  private handleReset = (): void => {
    this.setState({ hasError: false, errorMessage: "" });
  };

  override render(): React.ReactNode {
    if (this.state.hasError) {
      return (
        <div className="error-boundary-shell">
          <div className="error-boundary-card">
            <div className="error-boundary-header">
              <AlertTriangle size={18} className="text-rose" />
              <span>Console Runtime Fault</span>
            </div>
            <p className="error-boundary-msg mono">{this.state.errorMessage}</p>
            <button
              type="button"
              className="btn btn-secondary"
              onClick={this.handleReset}
            >
              <RefreshCw size={14} />
              Recover Console
            </button>
          </div>
        </div>
      );
    }
    return this.props.children;
  }
}
