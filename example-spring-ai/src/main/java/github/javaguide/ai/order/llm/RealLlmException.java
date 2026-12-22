package github.javaguide.ai.order.llm;

/**
 * Raised when an OpenAI-compatible LLM invocation fails due to transport error, timeout,
 * blocked redirect, non-200 HTTP status, or malformed/empty response.
 *
 * <p>Messages are always sanitized and never echo API keys or raw HTTP error bodies.</p>
 */
public final class RealLlmException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RealLlmException(String message) {
        super(message);
    }

    public RealLlmException(String message, Throwable cause) {
        super(message, cause);
    }
}
