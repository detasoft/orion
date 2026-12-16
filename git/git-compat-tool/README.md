# Git compatibility exporter

Build the module with `./gradlew :git:git-compat-tool:shadowJar`. The runnable
artifact is `gradle/build/git-compat-tool/libs/git-compat-tool-0.1.0-all.jar`.

```sh
java -jar gradle/build/git-compat-tool/libs/git-compat-tool-0.1.0-all.jar \
  export --store /srv/orion/git --repository project --output /tmp/project.git
```

`--store` is the native repository provider's root directory. The source
repository must stay unchanged during export. The output path must not exist;
its parent directory must exist. The exporter creates a bare SHA-1 Git
repository, validates it with `git fsck --full`, then publishes it at the output
path. If conversion or validation fails, a new output path remains absent.
Publication creates the output directory exclusively and installs `HEAD` last.
If the process is interrupted abruptly during publication, it can leave an
incomplete directory that must be removed before retrying.

Tree entries are reordered according to Git's byte ordering. Referencing trees,
commits, tags, and refs receive the corresponding new object IDs. The mapping
from original to exported IDs is written to `orion-export/object-map.tsv` inside
the bare repository. A signed commit or tag is rejected if its signature would
need rewriting. The source repository and its fetch behavior are unchanged.
