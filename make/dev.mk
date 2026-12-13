ORION_DEV_DIR ?= $(or $(XDG_STATE_HOME),$(HOME)/.local/state)/orion/dev
ORION_ARGS ?=
AGENT_ARGS ?=
VITE_PORT ?= 4173
VITE_HOST ?= 127.0.0.1
ORION_BIND_ADDRESS ?= 127.0.0.1
ORION_GIT_PORT ?= 9419
export ORION_DEV_DIR ORION_BIND_ADDRESS ORION_HTTP_PORT ORION_SSH_PORT ORION_GIT_PORT VITE_HOST VITE_PORT

.PHONY: init-server run-server run-agent run-dev run-vite prepare-session run-session dev-help status stop restart

dev_gradle = MAKEFLAGS= MFLAGS= \
	ORION_SERVER_JAVA_OPTS="$${JAVA_OPTS}" JAVA_OPTS= ./gradlew --no-daemon --console=plain

run-server: ## Build and start Orion with Git span tracing
init-server: ## Initialize key material and run the Orion server for the first time
run-server init-server: export SERVER_TRACE = 1
init-server: export ORION_SERVER_INIT = 1
run-server init-server run-dev: export ORION_SERVER_ARGS = $(ORION_ARGS)
run-server init-server:
	$(dev_gradle) :bootstrap:runServer

run-agent run-dev: export ORION_AGENT_ARGS = $(AGENT_ARGS)
run-agent: ## Start the local agent
	$(dev_gradle) :agentd:runAgent

run-dev: export SERVICES ?=
run-dev: ## Start Orion and Vite, or select processes with SERVICES="server vite agent"
	$(dev_gradle) --parallel --continue runDev

run-vite: ## Start the local Vite server
	$(dev_gradle) :frontend-ui:runVite

prepare-session:
	$(dev_gradle) :agentd:prepareSession

run-session: export ORION_SESSION_COMMAND = $(COMMAND)
run-session: prepare-session ## Start a local terminal session; optionally set COMMAND
	exec "$${JAVA_HOME:+$$JAVA_HOME/bin/}java" -jar gradle/build/agentd/local-session/agentd.jar \
		terminal start --state-dir /tmp/orion-agentd-local -- "$$ORION_SESSION_COMMAND"

dev-help: ## List local development processes and Gradle tasks
	@$(dev_gradle) --quiet devHelp

status stop restart: export SERVICE ?=
status: ## Show recorded dev processes; optional SERVICE=server, agent or vite
	@$(dev_gradle) --quiet devStatus

stop: ## Stop dev processes by recorded PID; optional SERVICE=server, agent or vite
	@$(dev_gradle) --quiet devStop

restart: ## Restart the dev stack or one service selected with SERVICE
	$(MAKE) stop SERVICE=$(or $(SERVICE),vite)
	$(if $(SERVICE),,$(MAKE) stop SERVICE=server)
	$(MAKE) $(or $(if $(SERVICE),run-$(SERVICE)),run-dev)
