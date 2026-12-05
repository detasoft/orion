ORION_ROOT ?= $(CURDIR)/orion_root
ORION_ARGS ?=
NPM ?= npm
URL ?=
OBSERVE ?= 0
TEST ?=
AGENT_ARGS ?= --allow-unsecure
ORION_SSH_HOST ?= localhost
ORION_SSH_PORT ?= 8022
ORION_HTTP_HOST ?= localhost
ORION_HTTP_PORT ?= 8000
VITE_PORT ?= 4173
ORION_SSH_USER ?= root
TRACE_RULES ?= build-tools/trace-agent/git.trace
ORION_SSH_OPTIONS ?=
ORION_TOKEN_TTL_SECONDS ?= 3600
ORION_GIT_USER ?= $(ORION_SSH_USER)
ORION_REPOSITORY ?= project.git
ORION_REPOSITORY_NAME ?= $(patsubst %.git,%,$(ORION_REPOSITORY))
ORION_CLONE_DIR ?= $(CURDIR)/target/orion-clone
ORION_CHECK_RUN_ID := $(shell date -u +%Y%m%dT%H%M%SZ)
ORION_CHECK_REPOSITORY ?= orion-check-$(ORION_CHECK_RUN_ID).git
ORION_CHECK_PUSH_DIR ?= $(CURDIR)/target/orion-check-ssh-push
ORION_CHECK_SSH_CLONE_DIR ?= $(CURDIR)/target/orion-check-ssh-clone
ORION_CHECK_REPOSITORY_NAME ?= $(patsubst %.git,%,$(ORION_CHECK_REPOSITORY))
ORION_GIT_URL = ssh://$(ORION_GIT_USER)@$(ORION_SSH_HOST):$(ORION_SSH_PORT)/$(ORION_REPOSITORY)
ORION_HTTP_GIT_URL = http://$(ORION_HTTP_HOST):$(ORION_HTTP_PORT)/r/$(ORION_REPOSITORY)
ORION_CHECK_GIT_URL = ssh://$(ORION_GIT_USER)@$(ORION_SSH_HOST):$(ORION_SSH_PORT)/$(ORION_CHECK_REPOSITORY)
ORION_CHECK_HTTP_GIT_URL = http://$(ORION_HTTP_HOST):$(ORION_HTTP_PORT)/r/$(ORION_CHECK_REPOSITORY)
ISSUE_TOKEN_COMMAND = ssh $(ORION_SSH_OPTIONS) -o BatchMode=yes \
	-o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o GlobalKnownHostsFile=/dev/null \
	-o PreferredAuthentications=publickey -o PasswordAuthentication=no \
	-p $(ORION_SSH_PORT) -l root $(ORION_SSH_HOST) issue-token $(ORION_TOKEN_TTL_SECONDS)

.PHONY: init-server run-server run-agent run-dev run-session start-server
.PHONY: open-ui enroll-admin-key require-key-material-password
.PHONY: status stop issue-token issue-token-raw trace-upload trace-reload
.PHONY: browser-test browser-acme-test prepare-browser-test
.PHONY: ssh-state ssh-status list-repos clone-repository clone-repo clone-http-repo
.PHONY: admin-acl admin-acl-with-token
.PHONY: check-git-all check-jetty-git check-ssh-git check-ssh-git-clone check-ssh-git-push-create

ifneq ($(filter clone-http-repo,$(MAKECMDGOALS)),)
CLONE_HTTP_REPO_ARGS := $(filter-out clone-http-repo,$(MAKECMDGOALS))
ifneq ($(strip $(CLONE_HTTP_REPO_ARGS)),)
.PHONY: $(CLONE_HTTP_REPO_ARGS)
$(CLONE_HTTP_REPO_ARGS):
	@:
endif
endif

require-key-material-password:
	@test -n "$${ORION_KEY_MATERIAL_PASSWORD}" || { \
		echo 'ORION_KEY_MATERIAL_PASSWORD is required for the protected key-material store.' >&2; \
		exit 2; \
	}

enroll-admin-key: ## Enroll an admin SSH key
	@env -u ORION_ROOT_PASSWORD -u DISPLAY -u SSH_ASKPASS -u SSH_ASKPASS_REQUIRE \
		ssh $(ORION_SSH_OPTIONS) -o PreferredAuthentications=publickey,keyboard-interactive \
		-o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o GlobalKnownHostsFile=/dev/null \
		-o PasswordAuthentication=no -p $(ORION_SSH_PORT) \
		-l root $(ORION_SSH_HOST) enroll-key
	@printf 'Admin SSH key enrolled using the SSH client configuration.\n'

run-server: require-key-material-password ## Build and start Orion with Git span tracing
	node "$(CURDIR)/make/dev-process.cjs" run server -- \
		$(MAKE) --no-print-directory start-server SERVER_TRACE=1

run-agent: ## Start the local agent
	node "$(CURDIR)/make/dev-process.cjs" run agent -- \
		$(MAVEN) -pl agent/agentd -am -Pdev,run-agent \
		-Dagentd.run.arguments="$(AGENT_ARGS)" process-classes

run-dev: require-key-material-password ## Build without tests and start Orion alongside Vite
	VITE_BACKEND_URL="http://$(ORION_HTTP_HOST):$(ORION_HTTP_PORT)" VITE_PORT="$(VITE_PORT)" \
		node "$(CURDIR)/make/run-dev.cjs" "$(NPM)" \
		$(MAKE) --no-print-directory start-server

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
server_trace_opts += -javaagent:build-tools/trace-agent/target/trace-agent-1.0-SNAPSHOT-agent.jar=target/server-traces
endif
endif

start-server:
	$(MAVEN) package -Pdist -pl $(server_modules) -am -DskipTests -Dorion.distribution.archive.skip=true
	JAVA_OPTS="$(server_trace_opts) $${JAVA_OPTS}" exec "$(CURDIR)/core/bootstrap/target/orion-dist/bin/orion" run $(ORION_ARGS)

run-session: session-host ## Start a local terminal session; optionally set COMMAND
	$(MAVEN) package -Pdev,agentd-local-session -T 4 -q -pl agent/agentd -am -DskipTests \
		-Dagentd.local.command='$(COMMAND)'

init-server: ## Initialize key material and run the Orion server for the first time
	$(MAKE) run-server ORION_ARGS="--create-if-missing $(ORION_ARGS)"

open-ui: ## Open the running development UI already signed in; optionally set URL (default localhost:4173)
	node "$(CURDIR)/make/open-dev-ui.js" '$(if $(URL),$(URL),http://localhost:4173)'

status: ## Show local dev process status; optionally set SERVICE=server, agent or vite
	node "$(CURDIR)/make/dev-process.cjs" status $(SERVICE)

stop: ## Stop local dev processes; optionally set SERVICE=server, agent or vite
	node "$(CURDIR)/make/dev-process.cjs" stop $(SERVICE)

prepare-browser-test:
	@test -n '$(URL)' || { echo 'Set URL to the server under test; e.g. URL=http://localhost:8000' >&2; exit 2; }
	@case '$(OBSERVE)' in 0|1) ;; *) echo 'OBSERVE must be 0 or 1' >&2; exit 2;; esac
	@if [ '$(OBSERVE)' = 1 ]; then \
		node "$(CURDIR)/make/open-browser.cjs" \
			'http://localhost:6080/vnc.html?autoconnect=1' || \
			printf '%s\n' 'Open noVNC manually: http://localhost:6080/vnc.html?autoconnect=1'; \
	fi

## Test a running Orion; set URL, optionally OBSERVE=1 and TEST=<name-pattern>
browser-test: prepare-browser-test
	@printf '%s\n' 'Server under test: $(URL)' 'Browser (noVNC): http://localhost:6080/vnc.html?autoconnect=1'
	cd tests/integration-test/playwright && ORION_HTTP_URL='$(URL)' ORION_BROWSER_OBSERVE='$(OBSERVE)' \
		$(NPM) test -- --grep '$(TEST)'

## Test ACME issuance on a configured Orion; set URL, optionally OBSERVE=1
browser-acme-test: prepare-browser-test
	@printf '%s\n' 'Server under test: $(URL)' 'Browser (noVNC): http://localhost:6080/vnc.html?autoconnect=1'
	cd tests/integration-test/playwright && ORION_HTTP_URL='$(URL)' ORION_BROWSER_OBSERVE='$(OBSERVE)' \
		$(NPM) run test:acme -- --grep '$(TEST)'

# Scenario:
# 1. Export ORION_KEY_MATERIAL_PASSWORD, then initialize the server: make init-server
#    For subsequent starts: make run-server
#    To recover the root user and password: make run-server ORION_ARGS=--reset-root-pass
# 2. Enroll a key selected by the SSH client with the generated Orion root password.
# 3. Issue a temporary admin token and export it into the current shell:
#      eval "$$(make -s issue-token)"
# 3. Use that token for the HTTP admin API:
#      make admin-acl
# Or run both token issue and ACL request in one command:
#      make admin-acl-with-token
issue-token: ## Print a shell export for a temporary admin token
	@token="$$($(ISSUE_TOKEN_COMMAND))" || exit $$?; \
	printf 'export ORION_TOKEN=%s\n' "$$token"

trace-upload: ## Upload and apply trace rules over SSH; optionally set TRACE_RULES=file
	ssh $(ORION_SSH_OPTIONS) -T -p "$(ORION_SSH_PORT)" -l "$(ORION_SSH_USER)" "$(ORION_SSH_HOST)" trace-upload < "$(TRACE_RULES)"

trace-reload: ## Reapply the server's trace rules file over SSH
	ssh $(ORION_SSH_OPTIONS) -nT -p "$(ORION_SSH_PORT)" -l "$(ORION_SSH_USER)" "$(ORION_SSH_HOST)" trace-reload

issue-token-raw: ## Print a temporary admin token
	@$(ISSUE_TOKEN_COMMAND)

# SSH admin status:
#   make ssh-state
ssh-state: ## Query Orion state over SSH
	ssh $(ORION_SSH_OPTIONS) -p $(ORION_SSH_PORT) -l $(ORION_SSH_USER) $(ORION_SSH_HOST) state

ssh-status: ssh-state ## Alias for ssh-state

# List native repositories through the Orion SSH admin command:
#   make list-repos
list-repos: ## List repositories over SSH
	@ssh $(ORION_SSH_OPTIONS) -p $(ORION_SSH_PORT) \
		-l $(ORION_SSH_USER) $(ORION_SSH_HOST) repositories

# Clone a repository over Orion SSH:
#   make clone-repository ORION_GIT_USER=e2e ORION_REPOSITORY=project.git ORION_CLONE_DIR=target/project
clone-repository: ## Clone ORION_REPOSITORY over SSH
	GIT_SSH_COMMAND='ssh $(ORION_SSH_OPTIONS)' git clone $(ORION_GIT_URL) $(ORION_CLONE_DIR)

clone-repo: clone-repository ## Alias for clone-repository

# Clone a repository over Orion HTTP with an ephemeral bearer token:
#   make clone-http-repo project
clone-http-repo: ## Clone a named repository over HTTP
	@if [ "$(words $(CLONE_HTTP_REPO_ARGS))" -ne 1 ]; then \
		echo 'Usage: make clone-http-repo <repository>' >&2; \
		exit 2; \
	fi
	@token="$$($(ISSUE_TOKEN_COMMAND))" || exit $$?; \
	ORION_AUTH_HEADER="Authorization: Bearer $$token" \
		git --config-env=http.extraHeader=ORION_AUTH_HEADER clone \
		"http://$(ORION_HTTP_HOST):$(ORION_HTTP_PORT)/r/$(patsubst %.git,%,$(firstword $(CLONE_HTTP_REPO_ARGS))).git"

admin-acl: ## Query the admin ACL with ORION_TOKEN
	@test -n "$$ORION_TOKEN" || (echo 'ORION_TOKEN is required. Run: eval "$$(make -s issue-token)"' >&2; exit 1)
	curl -v http://$(ORION_HTTP_HOST):$(ORION_HTTP_PORT)/api/admin/acl -H "Authorization: Bearer $$ORION_TOKEN"

admin-acl-with-token: ## Issue a token and query the admin ACL
	@ORION_TOKEN="$$($(ISSUE_TOKEN_COMMAND))" || exit $$?; \
	curl -v http://$(ORION_HTTP_HOST):$(ORION_HTTP_PORT)/api/admin/acl -H "Authorization: Bearer $$ORION_TOKEN"

## Run all Git transport checks
check-git-all: check-ssh-git-push-create check-jetty-git check-ssh-git check-ssh-git-clone

# Check the Jetty HTTP Git smart discovery endpoint exposed by make run-server.
#   make check-jetty-git
check-jetty-git: ## Check HTTP Git discovery
	@token="$$($(ISSUE_TOKEN_COMMAND))" || exit $$?; \
	printf 'ORION_TOKEN=%s\n' "$$token"; \
	printf 'Checking Jetty HTTP Git discovery: %s/info/refs?service=git-upload-pack\n' "$(ORION_CHECK_HTTP_GIT_URL)"; \
	response="$$(curl -fsSi \
		-H "Authorization: Bearer $$token" \
		-H "Git-Protocol: version=2" \
		"$(ORION_CHECK_HTTP_GIT_URL)/info/refs?service=git-upload-pack" 2>&1)" || { \
			printf '%s\n' "$$response"; \
			echo "HTTP Git discovery failed. Make sure the native repository exists." >&2; \
			exit 1; \
		}; \
	printf '%s\n' "$$response"; \
	printf '%s\n' "$$response" | grep -qi '^content-type: application/x-git-upload-pack-advertisement' || \
		{ echo "Missing git-upload-pack advertisement content type" >&2; exit 1; }; \
	printf '%s\n' "$$response" | grep -a 'version 2' >/dev/null || \
		{ echo "Missing Git protocol v2 advertisement" >&2; exit 1; }; \
	printf '%s\n' "$$response" | grep -a 'fetch=' >/dev/null || \
		{ echo "Missing fetch capability advertisement" >&2; exit 1; }; \
	printf 'Jetty HTTP Git discovery OK: %s/info/refs?service=git-upload-pack\n' "$(ORION_CHECK_HTTP_GIT_URL)"

# Check Git upload-pack over Orion SSH exposed by make run-server.
#   make check-ssh-git
check-ssh-git: ## Check Git upload-pack over SSH
	@token="$$($(ISSUE_TOKEN_COMMAND))" || exit $$?; \
	printf 'ORION_TOKEN=%s\n' "$$token"; \
	printf 'Checking SSH Git upload-pack: %s\n' "$(ORION_CHECK_GIT_URL)"; \
	response="$$(GIT_TRACE_PACKET=1 GIT_SSH_COMMAND='ssh $(ORION_SSH_OPTIONS)' \
		git -c protocol.version=2 ls-remote "$(ORION_CHECK_GIT_URL)" 2>&1)" || { \
			printf '%s\n' "$$response"; \
			echo "SSH Git upload-pack failed. Make sure the native repository exists." >&2; \
			exit 1; \
		}; \
	printf '%s\n' "$$response"; \
	printf '%s\n' "$$response" | grep -a 'version 2' >/dev/null || \
		{ echo "Missing Git protocol v2 SSH advertisement" >&2; exit 1; }; \
	printf '%s\n' "$$response" | grep -a 'ls-refs' >/dev/null || \
		{ echo "Missing ls-refs capability advertisement" >&2; exit 1; }; \
	printf '%s\n' "$$response" | grep -a 'fetch=' >/dev/null || \
		{ echo "Missing fetch capability advertisement" >&2; exit 1; }; \
	printf 'SSH Git upload-pack OK: %s\n' "$(ORION_CHECK_GIT_URL)"

# Check that SSH push creates a missing native Git repository when authorized.
#   make check-ssh-git-push-create
check-ssh-git-push-create: ## Check SSH push repository creation
	rm -rf $(ORION_CHECK_PUSH_DIR)
	printf 'Checking SSH Git push auto-create: %s\n' "$(ORION_CHECK_GIT_URL)"
	git init $(ORION_CHECK_PUSH_DIR)
	printf 'orion git check\n' > $(ORION_CHECK_PUSH_DIR)/README.md
	git -C $(ORION_CHECK_PUSH_DIR) add README.md
	git -C $(ORION_CHECK_PUSH_DIR) \
		-c user.name='Orion Check' \
		-c user.email='orion-check@example.test' \
		commit -m 'orion check'
	GIT_SSH_COMMAND='ssh $(ORION_SSH_OPTIONS)' \
		git -C $(ORION_CHECK_PUSH_DIR) \
		-c protocol.version=2 \
		push $(ORION_CHECK_GIT_URL) HEAD:refs/heads/main
	printf 'SSH Git push auto-create OK: %s\n' "$(ORION_CHECK_GIT_URL)"

# Check full Git clone over Orion SSH exposed by make run-server.
#   make check-ssh-git-clone
check-ssh-git-clone: ## Check a full Git clone over SSH
	rm -rf $(ORION_CHECK_SSH_CLONE_DIR)
	printf 'Checking SSH Git clone: %s\n' "$(ORION_CHECK_GIT_URL)"
	GIT_SSH_COMMAND='ssh $(ORION_SSH_OPTIONS)' \
		git -c protocol.version=2 clone $(ORION_CHECK_GIT_URL) $(ORION_CHECK_SSH_CLONE_DIR)
	test -d $(ORION_CHECK_SSH_CLONE_DIR)/.git
	printf 'SSH Git clone OK: %s\n' "$(ORION_CHECK_GIT_URL)"
