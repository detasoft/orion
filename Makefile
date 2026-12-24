GRADLE ?= ./gradlew --console=plain
UV ?= uv
INTEGRATION_TEST_ARGS ?=
TEST_ANALYTICS_RUN_ID ?= $(shell date -u +%Y%m%dT%H%M%SZ)
TEST_ANALYTICS_ROOT ?= $(CURDIR)/target/test-analytics
TEST_ANALYTICS_DIR ?= $(TEST_ANALYTICS_ROOT)/$(TEST_ANALYTICS_RUN_ID)
TEST_ANALYTICS_TOP ?= 50
TEST_ANALYTICS_REPORT_ARGS ?=
TEST_JFR_GRADLE_ARGS ?=
SKILL_DIRS := $(sort $(dir $(wildcard .agents/skills/*/SKILL.md)))

.DEFAULT_GOAL := help

.PHONY: publish-github pmd test-infra arm64-test arm64-image arm64-image-test dist-arm64
.PHONY: help dist clean compile-only compile-all test test-all integration-test test-jfr test-jfr-report xml-schema \
	skill-check skills-check docker-exec \
	cargo-init rust-install session-host session-host-test session-host-linux-test

help: ## Show available goals and their descriptions
	@awk '\
		BEGIN { print "Available goals:" } \
		/^[[:alnum:]_.-]+:.*## / { \
			target = $$1; \
			sub(/:$$/, "", target); \
			sub(/^[^#]*## /, ""); \
			printf "  %-30s %s\n", target, $$0 \
		}' $(MAKEFILE_LIST)

docker-exec: ## Run CMD in orion-external-services; e.g. make docker-exec CMD='ps -ef'
	docker exec orion-external-services $(CMD)

dist: ## Package the Orion distribution
	$(GRADLE) dist

publish-github: ## Publish a host-platform archive; set VERSION and RELEASE_NOTES, and GPG_KEY for stable releases
	$(GRADLE) publishGithub "-Prevision=$$VERSION"

clean: ## Clean Gradle outputs
	$(GRADLE) clean

compile-only: ## Compile production code without compiling or running tests
	$(GRADLE) classes

compile-all: ## Compile production and test code without running tests
	$(GRADLE) testClasses

testArgs = -PtestPattern='$(TEST)' -PtestTrace='$(TRACE)'

test: ## Run unit tests; optional TEST, TRACE=1 or TRACE=directory
	$(GRADLE) --quiet test $(testArgs)

test-all: ## Run unit and integration tests; optional TEST, TRACE=1 or TRACE=directory
	$(GRADLE) --quiet test integrationTest distributionTest $(testArgs)

test-infra: ## Run Gradle plugin tests
	$(GRADLE) :buildSrc:test

.PHONY: test-trace trace-tree
test-trace: ## Run unit tests and show their trace tree; optional TEST and SPAN
	@$(GRADLE) --quiet test -PtestPattern='$(TEST)' -PtestTraceTree

trace-tree: ## Show elapsed time by span; optional TRACE directory, JOURNAL file, SPAN id or name
	@$(GRADLE) --quiet -p build-tools/trace-tree run

moduleProject = $(if $(filter :%,$(MODULE)),$(MODULE),:$(subst /,:,$(patsubst %/,%,$(MODULE))))

pmd: ## Report unused fields, methods, variables and fields that could be local; optional MODULE=...
	$(GRADLE) :build-tools:pmd-rules:analyze $(if $(MODULE),-PpmdModule='$(moduleProject)')

integration-test: ## Start external services and run integration tests; show the browser URL first
	@printf '%s\n' 'Browser (noVNC): http://localhost:6080/vnc.html?autoconnect=1'
	$(GRADLE) :tests:integration-test:integrationTest -PexternalServices $(INTEGRATION_TEST_ARGS)

xml-schema: ## Generate and compile the XML schema model
	$(GRADLE) :core:schema:generateXmlSchema

skill-check: ## Validate one skill; set SKILL=.agents/skills/<skill>
	@if [ -z "$(SKILL)" ]; then \
		printf '%s\n' "Usage: make skill-check SKILL=.agents/skills/<skill>" >&2; \
		exit 2; \
	fi
	$(UV) run --with pyyaml make/validate-skill.py "$(SKILL)"

skills-check: ## Validate all repository skills
	@for skill in $(SKILL_DIRS); do \
		$(UV) run --with pyyaml make/validate-skill.py "$$skill" || exit $$?; \
	done

cargo-init: ## Install rustup when Cargo is unavailable
	@if [ ! -x "$(HOME)/.cargo/bin/cargo" ]; then \
		curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs \
			| sh -s -- -y --profile minimal --no-modify-path --default-toolchain none; \
	fi

rust-install: cargo-init ## Install the pinned Rust toolchain
	@cd agent/session-host && $(HOME)/.cargo/bin/rustc --version

session-host session-host-test: export PATH := $(HOME)/.cargo/bin:$(PATH)
session-host: rust-install ## Build the session host release binary
	$(GRADLE) cargoBuild

session-host-test: rust-install ## Run session-host Rust tests
	$(GRADLE) cargoTest

COMMAND ?= $(SHELL)

arm64-image: ## Prepare or reuse the local Ubuntu ARM64 build disk
	@make/arm64-run.sh --prepare

arm64-image-test: ## Check the cached ARM64 tools and discard changes between builds
	@set -e; image=$$(make/arm64-run.sh --prepare); \
	before=$$(sha256sum "$$image"); \
	make/arm64-run.sh --builder bash -ec 'test "$$(uname -m)" = aarch64; \
		java -version; ~/.cargo/bin/rustc --version; make --version; gcc -dumpmachine; touch ~/marker'; \
	make/arm64-run.sh --builder test ! -e marker; \
	test "$$before" = "$$(sha256sum "$$image")"

dist-arm64: SHELL := /bin/bash
dist-arm64: ## Build HEAD on a disposable ARM64 guest and retrieve the Linux archive
	@set -euo pipefail; \
	mkdir -p gradle/build/arm64; \
	archive=gradle/build/arm64/orion-dist.tar.gz; \
	part=$$(mktemp "$$archive.XXXXXXXX"); \
	trap 'rm -f -- "$$part"' EXIT; \
	revision=$$(git rev-parse HEAD); \
	echo "Building $$revision on Linux ARM64"; \
	git archive "$$revision" | make/arm64-run.sh --builder bash -ec '\
		mkdir source && cd source; \
		tar -xf -; \
		export JAVA_HOME=/opt/temurin PATH="$$HOME/.cargo/bin:$$PATH"; \
		export JAVA_TOOL_OPTIONS="-XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=4"; \
		make dist GRADLE="./gradlew --no-daemon --console=plain --max-workers=3" >&2; \
		gradle/build/orion-dist/runtime/bin/java -version; \
		cat gradle/build/orion-dist.tar.gz' > "$$part"; \
	tar -tzf "$$part" orion/runtime/bin/java orion/lib/orion.jar; \
	mv -T "$$part" "$$archive"; \
	sha256sum "$$archive"

arm64-test: ## Check ARM64 guest architecture, command status and disk isolation across two boots
	@status=0; make/arm64-run.sh bash -ec 'test "$$(uname -m)" = aarch64; touch ~/orion-marker; exit 37' \
		|| status=$$?; test "$$status" = 37
	@make/arm64-run.sh test ! -e orion-marker

session-host-linux-test: ## Run session-host tests on the configured Linux host
	@sh make/session-host-linux-test.sh

test-jfr: ## Run tests with JFR analytics
	@status=0; \
	$(GRADLE) test -PorionTestAnalyticsDir="$(TEST_ANALYTICS_DIR)" \
		$(TEST_JFR_GRADLE_ARGS) || status=$$?; \
	$(GRADLE) :tests:test-duration-recorder:analyticsReport \
		--args='"$(TEST_ANALYTICS_DIR)" $(TEST_ANALYTICS_TOP)' || exit $$?; \
	exit $$status

test-jfr-report: ## Generate a report from existing JFR analytics
	$(GRADLE) :tests:test-duration-recorder:analyticsReport \
		$(if $(strip $(TEST_ANALYTICS_REPORT_ARGS)),--args='$(TEST_ANALYTICS_REPORT_ARGS)')

include make/server.mk
include build-tools/local-run/dev.mk
include tests/test-support/Makefile
