package pro.deta.orion.bootstrap.config;

import lombok.Data;

@Data
public class ServerSigningConfig {
    private String algorithm = "RSA";
    private String alias = "server-signing-v1";
}
