package github.javaguide.remoting.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/** Local Netty demo only. Keep the credential out of RpcRequest, its toString and discovery. */
@Getter
@NoArgsConstructor
@AllArgsConstructor
public final class CredentialedRequest implements Serializable {
    private static final long serialVersionUID = 1L;

    private String credential;
    private RpcRequest request;
}
