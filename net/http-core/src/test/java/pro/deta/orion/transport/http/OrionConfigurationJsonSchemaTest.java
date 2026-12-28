package pro.deta.orion.transport.http;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OrionConfigurationJsonSchemaTest {
    @Test
    void exposesOnlyBootstrapTransportConfiguration() {
        Map<String, Object> document = new OrionConfigurationJsonSchema().document();

        Map<?, ?> rootProperties = (Map<?, ?>) document.get("properties");
        Map<?, ?> transport = (Map<?, ?>) rootProperties.get("transport");
        Map<?, ?> transportProperties = (Map<?, ?>) transport.get("properties");

        List<String> transportPropertyNames = transportProperties.keySet().stream()
                .map(String::valueOf)
                .toList();
        assertThat(transportPropertyNames)
                .containsExactlyInAnyOrder("defaultAddress", "git", "ssh", "http");
        assertThat(transport.get("additionalProperties")).isEqualTo(false);
    }

    @Test
    void describesServerSigningByAliasAndAlgorithm() {
        Map<String, Object> document = new OrionConfigurationJsonSchema().document();
        Map<?, ?> signing = schemaAt(document, "bootstrap", "keyMaterial", "serverSigning");
        Map<?, ?> properties = (Map<?, ?>) signing.get("properties");

        assertThat(signing.get("additionalProperties")).isEqualTo(false);
        assertThat(properties.keySet()).isEqualTo(java.util.Set.of("alias", "algorithm"));
        assertThat(((Map<?, ?>) properties.get("alias")).get("type")).isEqualTo("string");
    }

    @Test
    void retainsStringItemsForStringCollections() {
        Map<String, Object> document = new OrionConfigurationJsonSchema().document();

        Map<?, ?> trustedProxyAddresses = schemaAt(
                document,
                "transport",
                "git",
                "packfileUri",
                "trustedProxyAddresses");

        assertThat(trustedProxyAddresses.get("items")).isEqualTo(Map.of("type", "string"));
    }

    private static Map<?, ?> schemaAt(Map<String, Object> document, String... propertyNames) {
        Map<?, ?> schema = document;
        for (String propertyName : propertyNames) {
            Map<?, ?> properties = (Map<?, ?>) schema.get("properties");
            schema = (Map<?, ?>) properties.get(propertyName);
        }
        return schema;
    }
}
