.DEFAULT_GOAL := test

MAVEN ?= ./mvnw
runs := target/manual-traces
report := target/failsafe-reports/pro.deta.orion.tracetest.TraceAgentIT.txt

.PHONY: test results
test:
	@mkdir -p "$(runs)"
	@set -eu; run=$$(mktemp -d "$(CURDIR)/$(runs)/run.XXXXXX"); \
		echo "Recording TraceAgentIT in $$run"; \
		$(MAKE) -C ../.. test-all MODULE=tests/test-trace-agent TEST=TraceAgentIT \
			MAVEN="$(MAVEN) -Dmaven.build.cache.enabled=false -Dorion.trace.testOutput=\"$$run\"" </dev/null; \
		test -s "$$run/spans.tsv"; \
		cp "$(report)" "$$run/report.txt"; \
		printf '%s\n' "$$run" > "$(runs)/latest"; \
		$(MAKE) results

results:
	@test -s "$(runs)/latest" || { echo "Run 'make test' in this module first." >&2; exit 1; }
	@set -eu; run=$$(cat "$(runs)/latest"); \
		cat "$$run/report.txt"; \
		printf '\nJournal: %s/spans.tsv\n' "$$run"; \
		cat "$$run/spans.tsv"
