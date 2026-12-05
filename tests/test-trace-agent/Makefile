trace_module := $(abspath $(dir $(lastword $(MAKEFILE_LIST))))
trace_runs := $(trace_module)/target/manual-traces
trace_report := $(trace_module)/target/failsafe-reports/pro.deta.orion.tracetest.TraceAgentIT.txt
MAVEN ?= ./mvnw

ifeq ($(CURDIR),$(trace_module))
.DEFAULT_GOAL := test
.PHONY: test results
test: test-trace
results: test-trace-results
endif

.PHONY: test-trace test-trace-results
test-trace: ## Run the two-JVM trace test and display its journal
	@mkdir -p "$(trace_runs)"
	@set -e; run=$$(mktemp -d "$(trace_runs)/run.XXXXXX"); \
		echo "Span journal: $$run/spans.tsv"; \
		$(MAKE) -C "$(trace_module)/../.." test-all MODULE=tests/test-trace-agent TEST=TraceAgentIT \
			MAVEN="$(MAVEN) -Dmaven.build.cache.enabled=false -Dorion.trace.testOutput=\"$$run\"" </dev/null; \
		test -s "$$run/spans.tsv"; \
		cp "$(trace_report)" "$$run/report.txt"; \
		echo "$$run" > "$(trace_runs)/latest"; \
		cat "$$run/report.txt" "$$run/spans.tsv"

test-trace-results: ## Show the report and journal from the last successful manual trace test
	@test -s "$(trace_runs)/latest" || { echo "Run 'make test-trace' first." >&2; exit 1; }
	@run=$$(cat "$(trace_runs)/latest") && echo "Span journal: $$run/spans.tsv" && cat "$$run/report.txt" "$$run/spans.tsv"
