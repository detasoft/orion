package pro.deta.orion.keymaterial;

import java.time.Duration;

public final class KeyMaterialConstants {
    public static final String DEFAULT_KEY_STORE_TYPE = "PKCS12";
    public static final int RSA_KEY_SIZE_BITS = 2048;
    public static final int EC_KEY_SIZE_BITS = 256;
    public static final String STORAGE_CERTIFICATE_ORGANIZATION = "Orion Storage";
    public static final Duration DEFAULT_STORAGE_CERTIFICATE_VALIDITY = Duration.ofDays(3650);
    public static final Duration STORAGE_CERTIFICATE_NOT_BEFORE_SKEW = Duration.ofMinutes(1);
    public static final int STORAGE_CERTIFICATE_SERIAL_BITS = 159;

    private KeyMaterialConstants() {
    }
}
