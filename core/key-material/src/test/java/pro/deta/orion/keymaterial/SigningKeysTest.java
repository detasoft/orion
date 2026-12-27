package pro.deta.orion.keymaterial;

import org.junit.jupiter.api.Test;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SigningKeysTest {
    @Test
    void selectsFullIdentitiesWithoutOrderingDifferentAliases() {
        KeyMaterialId active = new KeyMaterialId("signing", 2);
        KeyMaterialId retained = new KeyMaterialId("signing", 1);
        KeyMaterialId unrelated = new KeyMaterialId("other", 20);
        OrionKeyMaterial selected = new OrionKeyMaterial().selectSigningKeys(
                List.of(active, retained, unrelated, retained, active));
        assertThat(selected.signingKey()).isEqualTo(active);
        assertThat(selected.verificationKeys()).containsExactly(active, retained, unrelated);
    }

    @Test
    void rejectsMissingReferences() {
        assertThatThrownBy(() -> new OrionKeyMaterial().selectSigningKeys(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrionKeyMaterial().selectSigningKeys(
                java.util.Arrays.asList((KeyMaterialId) null)))
                .isInstanceOf(NullPointerException.class);
    }
}
