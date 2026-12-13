GRADLE ?= ./gradlew --console=plain
GITHUB_REPO ?= detasoft/orion
TEST_TIMEOUT ?= 20m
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

.PHONY: publish-github pmd
.PHONY: help dist clean compile-only compile-all test test-all integration-test test-jfr test-jfr-report xml-schema \
	skill-check skills-check docker-exec build-processes \
	cargo-init rust-install session-host session-host-test session-host-linux-test

help: ## Show available goals and their descriptions
	@awk '\
		BEGIN { print "Available goals:" } \
		/^## / { pending = substr($$0, 4); next } \
		/^[[:alnum:]_.-]+:[^=]/ { \
			target = $$1; \
			sub(/:$$/, "", target); \
			desc = ""; \
			if ($$0 ~ /## /) { \
				desc = $$0; \
				sub(/^[^#]*## /, "", desc); \
			} else if (pending != "") { \
				desc = pending; \
			} \
			if (desc != "") { \
				printf "  %-30s %s\n", target, desc; \
			} \
			pending = ""; \
			next; \
		} \
		{ pending = "" } \
		' $(MAKEFILE_LIST)

docker-exec: ## Run CMD in orion-external-services; e.g. make docker-exec CMD='ps -ef'
	docker exec orion-external-services $(CMD)

build-processes: ## Show running Gradle builds and Make test processes
	@ps -axo pid,ppid,etime,state,command | \
		rg '^[[:space:]]*PID|[o]rg[.]gradle[.]launcher|[m]ake test'

dist: ## Package the bootstrap distribution
	$(GRADLE) :bootstrap:distributionArchive

publish-github: ## Publish a host-platform archive; set VERSION and RELEASE_NOTES, and GPG_KEY for stable releases
	@set -eu; \
		printf '%s\n' '$(VERSION)' | grep -Eq '^[0-9][A-Za-z0-9._-]*$$' \
			|| { echo 'Set VERSION, e.g. VERSION=1.0-SNAPSHOT.' >&2; exit 2; }; \
		test -f '$(RELEASE_NOTES)' \
			|| { echo 'Set RELEASE_NOTES to the approved release notes file.' >&2; exit 2; }; \
		prerelease=; \
		case '$(VERSION)' in *-SNAPSHOT) prerelease=--prerelease ;; \
			*) test -n '$(GPG_KEY)' || { echo 'Set GPG_KEY for a stable release.' >&2; exit 2; } ;; esac; \
		tag='v$(VERSION)'; \
		test "$$(git rev-parse "$$tag^{commit}")" = "$$(git rev-parse HEAD)" \
			|| { echo 'Check out the release tag before publishing.' >&2; exit 2; }; \
		test -z "$$(git status --porcelain)" \
			|| { echo 'Commit or stash working-tree changes before publishing.' >&2; exit 2; }; \
		gh auth status --hostname github.com; \
		test "$$(gh api 'repos/$(GITHUB_REPO)/commits/'"$$tag" --jq .sha)" = "$$(git rev-parse HEAD)" \
			|| { echo 'Push the release tag to GitHub before publishing.' >&2; exit 2; }; \
		$(GRADLE) :bootstrap:distributionArchive :bootstrap:cyclonedxDirectBom -Prevision='$(VERSION)'; \
		platform=$$(uname -s | tr '[:upper:]' '[:lower:]'); \
		asset="orion-$(VERSION)-$$platform-$$(uname -m).tar.gz"; \
		mkdir -p gradle/build/bootstrap/release; \
		cp gradle/build/bootstrap/orion-dist.tar.gz "gradle/build/bootstrap/release/$$asset"; \
		cp gradle/build/bootstrap/bom.json "gradle/build/bootstrap/release/$$asset.cyclonedx.json"; \
		cd gradle/build/bootstrap/release; \
		shasum -a 256 "$$asset" > "$$asset.sha256"; \
		set -- "$$asset" "$$asset.sha256" "$$asset.cyclonedx.json"; \
		if [ -z "$$prerelease" ]; then \
			gpg --armor --detach-sign --local-user '$(GPG_KEY)' --output "$$asset.asc" "$$asset"; \
			set -- "$$@" "$$asset.asc"; \
		fi; \
		if gh release view "$$tag" --repo '$(GITHUB_REPO)' >/dev/null 2>&1; then \
			gh release upload "$$tag" "$$@" --repo '$(GITHUB_REPO)'; \
		else \
			gh release create "$$tag" "$$@" --repo '$(GITHUB_REPO)' --verify-tag \
				--title 'Orion $(VERSION)' --notes-file '$(abspath $(RELEASE_NOTES))' $$prerelease; \
		fi

clean: ## Clean Gradle outputs
	$(GRADLE) clean

compile-only: ## Compile production code without compiling or running tests
	$(GRADLE) classes

compile-all: ## Compile production and test code without running tests
	$(GRADLE) testClasses

moduleProject = $(if $(filter :%,$(MODULE)),$(MODULE),:$(notdir $(patsubst %/,%,$(MODULE))))
testTasks = $(if $(MODULE),$(if $(filter test-all,$@),$(moduleProject):integrationTest,$(moduleProject):test),\
	test $(if $(filter test-all,$@),integrationTest))
testHash := \#
testFilter = $(if $(TEST),--tests '$(subst $(testHash),.,$(TEST))')

ifneq ($(strip $(TRACE)),)
trace_args = -PtraceWeave -Dorion.trace.directory="$(abspath $(if $(filter 1,$(TRACE)),target/test-traces,$(TRACE)))"
endif

test: ## Run unit tests; optional MODULE+TEST, TRACE=1 or TRACE=directory
test-all: ## Run unit and integration tests; optional MODULE+TEST, TRACE=1 or TRACE=directory
test test-all:
	@if { [ -n '$(strip $(value MODULE))' ] && [ -z '$(strip $(value TEST))' ]; } \
		|| { [ -z '$(strip $(value MODULE))' ] && [ -n '$(strip $(value TEST))' ]; }; then \
		echo 'Set both MODULE and TEST for focused tests.' >&2; exit 2; \
	fi
	timeout --verbose --kill-after=10s $(TEST_TIMEOUT) \
		$(GRADLE) --quiet $(trace_args) $(testTasks) $(testFilter)

trace_tree_class := target/trace-tree/pro/deta/orion/trace/TraceTree.class
.PHONY: trace-tree
trace-tree: export ORION_SPAN_SELECTOR := $(SPAN)
trace-tree: export ORION_TREE_JOURNAL := $(if $(JOURNAL),$(JOURNAL),$(if $(filter-out 1,$(TRACE)),$(TRACE),target/test-traces)/spans.tsv)
trace-tree: $(trace_tree_class) ## Show elapsed time by span; optional TRACE directory, JOURNAL file, SPAN id or name
	@java -cp target/trace-tree pro.deta.orion.trace.TraceTree "$$ORION_TREE_JOURNAL" "$$ORION_SPAN_SELECTOR"

$(trace_tree_class): build-tools/trace-agent/src/main/java/pro/deta/orion/trace/TraceTree.java
	@mkdir -p target/trace-tree
	@javac -d target/trace-tree "$<"

pmd: ## Report unused fields, methods, variables and fields that could be local; optional MODULE=...
	$(GRADLE) :pmd-rules:analyze $(if $(MODULE),-PpmdModule='$(moduleProject)')

integration-test: ## Start external services and run integration tests; show the browser URL first
	@printf '%s\n' 'Browser (noVNC): http://localhost:6080/vnc.html?autoconnect=1'
	$(GRADLE) :integration-test:integrationTest -PexternalServices $(INTEGRATION_TEST_ARGS)

xml-schema: ## Generate and compile the XML schema model
	$(GRADLE) :schema:generateXmlSchema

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

session-host: rust-install ## Build the session host release binary
	cd agent/session-host && $(HOME)/.cargo/bin/cargo build --release

session-host-test: rust-install ## Run session-host Rust tests
	cd agent/session-host && $(HOME)/.cargo/bin/cargo test --locked

COMMAND ?= $(SHELL)

SESSION_HOST_LINUX_HOST ?= root@gw.ntechs.ru
SESSION_HOST_LINUX_PORT ?= 30022
SESSION_HOST_LINUX_REMOTE_ROOT ?= /root/orion-session-host-linux
SESSION_HOST_LINUX_CC ?= /usr/bin/cc
SESSION_HOST_LINUX_AR ?= /usr/bin/ar
SESSION_HOST_LINUX_TOOLCHAIN_BIN ?= /root/.cargo/bin
SESSION_HOST_LINUX_CFLAGS ?=
SESSION_HOST_LINUX_SSH ?= ssh
SESSION_HOST_LINUX_SCP ?= scp

session-host-linux-test: ## Run session-host tests on the configured Linux host
	@SESSION_HOST_LINUX_HOST="$(SESSION_HOST_LINUX_HOST)" \
		SESSION_HOST_LINUX_PORT="$(SESSION_HOST_LINUX_PORT)" \
		SESSION_HOST_LINUX_REMOTE_ROOT="$(SESSION_HOST_LINUX_REMOTE_ROOT)" \
		SESSION_HOST_LINUX_CC="$(SESSION_HOST_LINUX_CC)" \
		SESSION_HOST_LINUX_AR="$(SESSION_HOST_LINUX_AR)" \
		SESSION_HOST_LINUX_TOOLCHAIN_BIN="$(SESSION_HOST_LINUX_TOOLCHAIN_BIN)" \
		SESSION_HOST_LINUX_CFLAGS="$(SESSION_HOST_LINUX_CFLAGS)" \
		SESSION_HOST_LINUX_SSH="$(SESSION_HOST_LINUX_SSH)" \
		SESSION_HOST_LINUX_SCP="$(SESSION_HOST_LINUX_SCP)" \
		sh make/session-host-linux-test.sh

test-jfr: ## Run tests with JFR analytics
	@status=0; \
	$(GRADLE) test -PorionTestAnalyticsDir="$(TEST_ANALYTICS_DIR)" \
		$(TEST_JFR_GRADLE_ARGS) || status=$$?; \
	$(GRADLE) :test-duration-recorder:analyticsReport \
		--args='"$(TEST_ANALYTICS_DIR)" $(TEST_ANALYTICS_TOP)' || exit $$?; \
	exit $$status

test-jfr-report: ## Generate a report from existing JFR analytics
	$(GRADLE) :test-duration-recorder:analyticsReport \
		$(if $(strip $(TEST_ANALYTICS_REPORT_ARGS)),--args='$(TEST_ANALYTICS_REPORT_ARGS)')

include make/server.mk
include make/dev.mk
include tests/test-support/Makefile
