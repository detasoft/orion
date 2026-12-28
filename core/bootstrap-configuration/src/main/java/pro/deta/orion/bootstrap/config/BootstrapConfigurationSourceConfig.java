package pro.deta.orion.bootstrap.config;

import lombok.Data;

@Data
public class BootstrapConfigurationSourceConfig extends BootstrapSourceConfig {
    private String branch;

    public BootstrapConfigurationSourceConfig() {
        super.setPath("orion.xml");
    }

    @Override
    public String selectedRef() {
        return branch == null || branch.isBlank() ? super.selectedRef() : branch;
    }
}
