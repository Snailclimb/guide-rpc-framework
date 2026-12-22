package github.javaguide.ai.order.server;

import github.javaguide.remoting.transport.RpcRequestTransport;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

/** Two sessions issued at trusted application startup. No login or issuance RPC is exposed. */
public final class DemoSessions {
    private static final SecureRandom RANDOM = new SecureRandom();

    public final Session first = new Session("user-1001");
    public final Session second = new Session("user-2002");

    private final Map<String, String> principals = Map.of(
            first.credential, first.principal, second.credential, second.principal);
    private final Instant expiresAt;

    public DemoSessions() {
        this(Duration.ofMinutes(15));
    }

    public DemoSessions(Duration lifetime) {
        expiresAt = Instant.now().plus(lifetime);
    }

    public String authenticate(String credential) {
        return credential != null && Instant.now().isBefore(expiresAt) ? principals.get(credential) : null;
    }

    public static final class Session {
        private final String principal;
        private final String credential;

        private Session(String principal) {
            this.principal = principal;
            byte[] bytes = new byte[32];
            RANDOM.nextBytes(bytes);
            credential = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }

        public String principal() {
            return principal;
        }

        public RpcRequestTransport bind(NettyRpcClient client) {
            return client.withLocalCredential(credential);
        }
    }
}
