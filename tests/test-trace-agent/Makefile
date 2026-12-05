trace_module := $(abspath $(dir $(lastword $(MAKEFILE_LIST))))
TRACE_DIR ?= $(trace_module)/target/manual-traces/current
trace_output := $(if $(filter /%,$(TRACE_DIR)),$(TRACE_DIR),$(CURDIR)/$(TRACE_DIR))
MAVEN ?= ./mvnw

ifeq ($(CURDIR),$(trace_module))
.DEFAULT_GOAL := test
.PHONY: test results
test: test-trace
results: test-trace-results
endif

.PHONY: test-trace test-trace-results
test-trace: ## Run TraceAgentIT and display its journal; optional TRACE_DIR
	@echo "Span journal: $(trace_output)/spans.tsv"
	cd "$(trace_module)/../.." && $(MAVEN) verify -pl :test-trace-agent -am -Pdev -q \
		-Dmaven.build.cache.enabled=false "-Dorion.trace.testOutput=$(trace_output)" \
		$(if $(LOG),-l "$(LOG)") </dev/null
	@cp "$(trace_module)/target/failsafe-reports/pro.deta.orion.tracetest.TraceAgentIT.txt" "$(trace_output)/report.txt"
	@cat "$(trace_output)/report.txt" "$(trace_output)/spans.tsv"

test-trace-results: ## Display the saved TraceAgentIT report and journal; optional TRACE_DIR
	@cat "$(trace_output)/report.txt" "$(trace_output)/spans.tsv"
