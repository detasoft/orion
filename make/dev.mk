ORION_DEV_PROCESS_LOG ?= $(CURDIR)/target/dev-processes/processes.tsv
ORION_ARGS ?=
AGENT_ARGS ?= --allow-unsecure
VITE_PORT ?= 4173

.PHONY: init-server run-server run-agent run-dev run-vite run-session start-server
.PHONY: require-key-material-password status stop

require-key-material-password:
	@test -n "$${ORION_KEY_MATERIAL_PASSWORD}" || { \
		echo 'ORION_KEY_MATERIAL_PASSWORD is required for the protected key-material store.' >&2; \
		exit 2; \
	}

run-server: require-key-material-password ## Build and start Orion with Git span tracing
	$(MAKE) --no-print-directory start-server SERVER_TRACE=1

run-agent: ## Start the local agent
	ORION_DEV_PROCESS_LOG="$(ORION_DEV_PROCESS_LOG)" $(MAVEN) -pl agent/agentd -am -Pdev,run-agent \
		-Dagentd.run.arguments="$(AGENT_ARGS)" process-classes

run-dev: require-key-material-password ## Build without tests and start Orion alongside Vite
	$(MAKE) --no-print-directory -j2 start-server run-vite

run-vite:
	ORION_DEV_PROCESS_LOG="$(ORION_DEV_PROCESS_LOG)" VITE_PORT="$(VITE_PORT)" \
		VITE_BACKEND_URL="http://$(ORION_HTTP_HOST):$(ORION_HTTP_PORT)" \
		BROWSER="$${BROWSER:-$(CURDIR)/make/open-dev-ui.js}" \
		$(NPM) --prefix net/frontend/ui run dev -- --open

server_modules := core/bootstrap
ifeq ($(SERVER_TRACE),1)
server_modules := core/bootstrap,:trace-agent
server_rules := target/server-traces/git.trace
server_trace_opts := -Dorion.trace.rules=$(server_rules)
$(server_rules):
	@mkdir -p "$(@D)"
	@cp build-tools/trace-agent/git.trace "$@"

start-server: $(server_rules)
ifeq ($(findstring /trace-agent-,$(filter -javaagent:%,$(JAVA_OPTS))),)
server_trace_opts += -javaagent:build-tools/trace-agent/target/trace-agent-0.1.0-agent.jar=target/server-traces
endif
endif

start-server:
	MAKEFLAGS= MFLAGS= $(MAVEN) package -Pdist -pl $(server_modules) -am \
		-DskipTests -Dorion.distribution.archive.skip=true
	ORION_DEV_PROCESS_LOG="$(ORION_DEV_PROCESS_LOG)" JAVA_OPTS="$(server_trace_opts) $${JAVA_OPTS}" \
		exec "$(CURDIR)/core/bootstrap/target/orion-dist/bin/orion" run $(ORION_ARGS)

run-session: session-host ## Start a local terminal session; optionally set COMMAND
	$(MAVEN) package -Pdev,agentd-local-session -T 4 -q -pl agent/agentd -am -DskipTests \
		-Dagentd.local.command='$(COMMAND)'

init-server: ## Initialize key material and run the Orion server for the first time
	$(MAKE) run-server ORION_ARGS="--create-if-missing $(ORION_ARGS)"

dev_status_service = $(if $(filter-out server agent vite,$(SERVICE)),$(error Unknown SERVICE: $(SERVICE)),$(SERVICE))

define live_dev_processes
	state() { LC_ALL=C TZ=UTC ps -p "$$1" -o lstart= -o stat= | awk 'NF>1 && $$NF !~ /^Z/ { NF--; $$1=$$1; print }'; }; \
	file="$(ORION_DEV_PROCESS_LOG)"; \
	if [ -r "$$file" ]; then \
		awk -F '\t' -v service="$(dev_status_service)" \
			'NF==6 && (service=="" || $$2==service) && $$2 ~ /^(server|vite|agent)$$/ && $$3 ~ /^[1-9][0-9]*$$/ \
				{ key=$$2 FS $$3 FS $$4; if ($$1=="start") active[key]=$$0; else if ($$1=="stop") delete active[key] } \
				END { for (key in active) print active[key] }' "$$file" | sort | \
		while IFS="$$(printf '\t')" read -r event service pid started ports home; do \
			[ -n "$$started" ] && [ "$$(state "$$pid")" = "$$started" ] || continue; \
			$(1); \
		done; \
	fi
endef

status: ## Show dev process PID, ports, directory and commands; optional SERVICE=server, agent or vite
	@printf 'Checkout: %s\nJournal: %s\n\n' "$(CURDIR)" "$(ORION_DEV_PROCESS_LOG)"
	@printf '%-8s %-8s %-18s %s\n' SERVICE PID PORT HOME
	@$(call live_dev_processes,printf '%-8s %-8s %-18s %s\n' "$$service" "$$pid" "$$ports" "$$home")
	@printf '\n%-8s %-40s %s\n' SERVICE START RESTART
	@printf '%-8s %-40s %s\n' \
		server 'make run-server' 'make stop SERVICE=server && make run-server' \
		vite 'npm --prefix net/frontend/ui run dev' 'make stop SERVICE=vite && npm --prefix net/frontend/ui run dev' \
		agent 'make run-agent' 'make stop SERVICE=agent && make run-agent'
	@printf '\nInitialize server: make init-server\nStop all: make stop\n'
	@$(call live_dev_processes,if [ "$$service" = server ] && [ "$${home##*/}" = orion_root ]; then \
		quote() { printf '%s\n' "$$1" | sed "s/'/'\\\\''/g; s/^/'/; s/$$/'/"; }; \
		printf 'Delete repositories and keys after checking the path: make stop ORION_DEV_PROCESS_LOG=%s && rm -ri -- %s\n' \
			"$$(quote "$$file")" "$$(quote "$$home")"; \
	fi)

stop: ## Stop verified dev processes; optionally set SERVICE=server, agent or vite
	@$(call live_dev_processes,kill -TERM "$$pid" || exit 1; \
		for attempt in 1 2 3 4 5 6 7 8 9 10; do \
			[ "$$(state "$$pid")" = "$$started" ] || break; sleep 1; \
		done; \
		if [ "$$(state "$$pid")" = "$$started" ]; then \
			printf '%s: PID %s did not stop\n' "$$service" "$$pid" >&2; exit 1; \
		fi; printf '%s: stopped (PID %s)\n' "$$service" "$$pid")
	@# The old launcher owns its child process group and removes its PID file on shutdown.
	@state() { LC_ALL=C ps -p "$$1" -o lstart= -o stat= | awk 'NF>1 && $$NF !~ /^Z/ { NF--; $$1=$$1; print }'; }; \
	tab="$$(printf '\t')"; launcher="$(CURDIR)/make/dev-process.cjs"; \
	for service in $(or $(dev_status_service),server agent vite); do \
		file="$${ORION_DEV_RUN_DIR:-target/dev-processes}/$$service.pid"; \
		[ -r "$$file" ] || continue; \
		entry="$$(jq -r '.owner | select((.pid | tostring | test("^[1-9][0-9]*$$")) and (.started | type == "string")) \
			| [.pid, .started] | @tsv' "$$file")" || exit 1; \
		pid="$${entry%%"$$tab"*}"; started="$${entry#*"$$tab"}"; \
		[ -n "$$started" ] && [ "$$(state "$$pid")" = "$$started" ] || continue; \
		command="$$(ps -ww -p "$$pid" -o command=)" || continue; \
		executable="$${command%% *}"; \
		[ "$${executable##*/}" = node ] || continue; \
		case "$${command#* }" in "$$launcher run $$service -- "*) ;; *) continue ;; esac; \
		[ "$$(state "$$pid")" = "$$started" ] || continue; \
		kill -TERM "$$pid" || exit 1; \
		for attempt in 1 2 3 4 5 6 7 8 9 10 11 12; do \
			[ "$$(state "$$pid")" = "$$started" ] || break; sleep 1; \
		done; \
		if [ "$$(state "$$pid")" = "$$started" ]; then \
			printf '%s: launcher PID %s did not stop\n' "$$service" "$$pid" >&2; exit 1; \
		fi; \
		printf '%s: stopped (launcher PID %s)\n' "$$service" "$$pid"; \
	done
