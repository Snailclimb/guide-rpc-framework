package github.javaguide.ai.order.llm;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Validated configuration for an OpenAI-compatible Chat Completions endpoint.
 *
 * <p>Security constraints:</p>
 * <ul>
 *   <li>Only allows {@code https://} URLs or explicit loopback {@code http://} literals
 *       ({@code localhost}, {@code 127.x.y.z}, {@code ::1}) without performing DNS resolution.</li>
 *   <li>Rejects API keys containing whitespace, CR/LF, control characters, or non-ASCII characters
 *       before reaching JDK {@code HttpRequest.Builder.header(...)}, returning fixed messages.</li>
 *   <li>Never echoes the API key, full URL, or credentials in exceptions or {@link #toString()}.</li>
 * </ul>
 */
public final class RealLlmConfig {

    public static final String ENV_BASE_URL = "RPC_AI_BASE_URL";
    public static final String ENV_MODEL = "RPC_AI_MODEL";
    public static final String ENV_API_KEY = "RPC_AI_API_KEY";

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private static final Pattern IPV4_LOOPBACK_LITERAL = Pattern.compile(
            "^127\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
                    + "\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
                    + "\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");

    private final URI chatCompletionsUri;
    private final String model;
    private final String apiKey;
    private final Duration connectTimeout;
    private final Duration requestTimeout;

    public RealLlmConfig(String baseUrl, String model, String apiKey,
                         Duration connectTimeout, Duration requestTimeout) {
        this.chatCompletionsUri = normalizeAndValidateUri(baseUrl);
        this.model = validateModel(model);
        this.apiKey = validateApiKey(apiKey);
        this.connectTimeout = requirePositiveDuration(connectTimeout, "connectTimeout");
        this.requestTimeout = requirePositiveDuration(requestTimeout, "requestTimeout");
    }

    public static RealLlmConfig fromSystemEnv() {
        return fromEnv(System.getenv());
    }

    public static RealLlmConfig fromEnv(Map<String, String> env) {
        Objects.requireNonNull(env, "env map cannot be null");
        String baseUrl = env.get(ENV_BASE_URL);
        String model = env.get(ENV_MODEL);
        String apiKey = env.get(ENV_API_KEY);
        return new RealLlmConfig(baseUrl, model, apiKey,
                DEFAULT_CONNECT_TIMEOUT, DEFAULT_REQUEST_TIMEOUT);
    }

    public URI chatCompletionsUri() {
        return chatCompletionsUri;
    }

    public String model() {
        return model;
    }

    public String apiKey() {
        return apiKey;
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    @Override
    public String toString() {
        return "RealLlmConfig{scheme='" + chatCompletionsUri.getScheme() + '\''
                + ", host='" + chatCompletionsUri.getHost() + '\''
                + ", model='" + model + '\''
                + ", apiKey=[REDACTED]"
                + ", connectTimeout=" + connectTimeout
                + ", requestTimeout=" + requestTimeout + '}';
    }

    private static URI normalizeAndValidateUri(String rawBaseUrl) {
        if (rawBaseUrl == null || rawBaseUrl.isBlank()) {
            throw new IllegalArgumentException(
                    "Missing required configuration: " + ENV_BASE_URL
                            + " (please set environment variable " + ENV_BASE_URL + ")");
        }
        URI uri;
        try {
            uri = URI.create(rawBaseUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(ENV_BASE_URL + " is not a valid URI");
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IllegalArgumentException(
                    ENV_BASE_URL + " must include scheme https:// (or explicit loopback http:// for tests)");
        }
        String lowerScheme = scheme.toLowerCase();
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException(ENV_BASE_URL + " must include a valid host");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(ENV_BASE_URL + " must not contain embedded credentials");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(ENV_BASE_URL + " must not contain query or fragment");
        }
        if ("https".equals(lowerScheme)) {
            // Allowed for remote HTTPS endpoints
        } else if ("http".equals(lowerScheme)) {
            if (!isExplicitLoopbackLiteral(host)) {
                throw new IllegalArgumentException(
                        ENV_BASE_URL + " only allows http:// for explicit loopback literals "
                                + "(localhost, 127.x.y.z, ::1); use https:// for remote endpoints");
            }
        } else {
            throw new IllegalArgumentException(
                    ENV_BASE_URL + " must use https:// (or explicit loopback http:// for tests)");
        }

        String path = uri.getRawPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            path = "/chat/completions";
        } else {
            while (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            if (!path.endsWith("/chat/completions")) {
                path = path + "/chat/completions";
            }
        }

        try {
            return new URI(lowerScheme, null, host, uri.getPort(), path, null, null);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to normalize " + ENV_BASE_URL);
        }
    }

    /** Strict literal check without DNS resolution so arbitrary domains cannot bypass HTTPS. */
    private static boolean isExplicitLoopbackLiteral(String host) {
        String normalized = host.toLowerCase();
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return "localhost".equals(normalized)
                || "::1".equals(normalized)
                || "0:0:0:0:0:0:0:1".equals(normalized)
                || IPV4_LOOPBACK_LITERAL.matcher(normalized).matches();
    }

    private static String validateModel(String rawModel) {
        if (rawModel == null || rawModel.isBlank()) {
            throw new IllegalArgumentException(
                    "Missing required configuration: " + ENV_MODEL
                            + " (please set environment variable " + ENV_MODEL + ")");
        }
        String trimmed = rawModel.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new IllegalArgumentException(
                        "Invalid " + ENV_MODEL + ": contains forbidden whitespace or control characters");
            }
        }
        return trimmed;
    }

    /**
     * Rejects whitespace, CR/LF, control chars, and non-ASCII chars before header construction so
     * JDK HttpClient never echoes a malformed secret in an exception message.
     */
    private static String validateApiKey(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank()) {
            throw new IllegalArgumentException(
                    "Missing required configuration: " + ENV_API_KEY
                            + " (please set environment variable " + ENV_API_KEY + ")");
        }
        String trimmed = rawApiKey.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new IllegalArgumentException(
                        "Invalid " + ENV_API_KEY + ": contains forbidden whitespace or control characters");
            }
        }
        return trimmed;
    }

    private static Duration requirePositiveDuration(Duration duration, String name) {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return duration;
    }
}
