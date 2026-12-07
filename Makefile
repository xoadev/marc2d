# The Python tools, pinned in uv.lock: --frozen fails instead of changing it.
UV_RUN := uv run --frozen
PY_PATHS := custom_components tests
# Dependabot does not read Makefiles: bump these by hand. v0.24.0, the markdownlint-cli2 the CI action used, and the
# hassfest Home Assistant's action ran on 2026-12-07.
MARKDOWNLINT_IMAGE := davidanson/markdownlint-cli2:v0.24.0@sha256:70ead7c0352d22d04bbe612cd96b54ec591538d8f4626cafe391bb2ecf3639ca
HASSFEST_IMAGE := ghcr.io/home-assistant/hassfest@sha256:d39db55bc81232a76e262bfbbcd5779f9f5d96b8f9414b17f073cbc5f970ee07
# On acaixa's runners the job's Docker is a container apart, which sees none of the job's folders: a mounted folder
# would be an empty one, and its check would pass. So a container gets the repository's files copied in at $(1);
# $(2) are docker create's arguments. The proxy goes in too: it is the job's only way out there.
in_container = id=$$(docker create -e HTTP_PROXY -e HTTPS_PROXY -e NO_PROXY $(2)) && \
	trap 'docker container rm --force "$$id" >/dev/null' EXIT && \
	git ls-files -z --cached --others --exclude-standard | \
		tar -c --null -T - --ignore-failed-read --transform 's,^,$(patsubst /%,%,$(1))/,' | docker cp - "$$id:/" && \
	docker start --attach "$$id"

.DEFAULT_GOAL := help
.PHONY: help check lint test format build release app-check app-format integration-check integration-format \
	lint-app test-app check-release lint-integration test-integration lint-markdown lint-typos lint-shell \
	lint-workflows hassfest

help: ## Show this help
	@grep -E '^[a-z][a-z -]*:.*## ' $(MAKEFILE_LIST) | awk -F ':.*## ' '{printf "  %-20s %s\n", $$1, $$2}'

check: lint test build ## Run everything CI runs locally

lint: lint-app lint-integration lint-markdown lint-typos lint-shell lint-workflows ## Every linter: ktlint and Compose rules, ruff, markdownlint, typos, shellcheck and actionlint

test: test-app test-integration ## Every test: the app's and the integration's, with coverage

format: app-format integration-format ## Fix the formatting of all the code

build: ## Build the APK
	./kotlin build -m app

# It changes module.yaml only while building: the version of a release comes from convco.
release: ## Build the signed APK: needs VERSION, VERSION_CODE and app/keystore.properties
	@test -n "$(VERSION)" -a -n "$(VERSION_CODE)" || (echo "VERSION and VERSION_CODE are needed" && exit 1)
	@test -f app/keystore.properties || (echo "app/keystore.properties is needed" && exit 1)
	mkdir -p build
	cp app/module.yaml build/module.yaml.keep
	sed -i 's/^    versionName: .*/    versionName: $(VERSION)\n    versionCode: $(VERSION_CODE)\n    signing:\n      enabled: true/' app/module.yaml
	./kotlin build -m app -v release; status=$$?; cp build/module.yaml.keep app/module.yaml; exit $$status
	cp build/tasks/_app_buildAndroidRelease/gradle-project-release.apk build/marc2d.apk

# R8 shrinks and renames the release, and native code finds Java fields by name: v0.1.0 crashed on start because JNA's
# Pointer.peer was renamed. A debug build never shows it, so this builds the release, unsigned, and looks inside.
RELEASE_DIR := build/tasks/_app_buildAndroidRelease
RELEASE_DEX := build/release-dex
check-release: ## App: build the release and check R8 kept what native code looks up by name
	@# The build does not count app/proguard-rules.pro as an input: a cached release would hide a change to it.
	rm -rf $(RELEASE_DIR) $(RELEASE_DEX)
	./kotlin build -m app -v release
	unzip -q -o $(RELEASE_DIR)/gradle-project-release-unsigned.apk 'classes*.dex' -d $(RELEASE_DEX)
	@sdk=$$(sed -n 's/^sdk.dir=//p' $(RELEASE_DIR)/gradle-project/local.properties); \
	dexdump=$$(ls -d "$$sdk"/build-tools/*/dexdump | sort -V | tail -n 1); \
	for file in $(RELEASE_DEX)/*.dex; do "$$dexdump" "$$file"; done > $(RELEASE_DEX)/dump.txt; \
	grep -A 20 "Class descriptor  : 'Lcom/sun/jna/Pointer;'" $(RELEASE_DEX)/dump.txt | grep -q "name          : 'peer'" \
		|| { echo "R8 renamed com.sun.jna.Pointer.peer: voice would crash the release. Keep it in app/proguard-rules.pro" >&2; exit 1; }; \
	echo "R8 kept com.sun.jna.Pointer.peer"

app-check: lint-app test-app ## App: ktlint, Compose rules and tests

lint-app: ## App: ktlint and Compose rules
	./kotlin check ktlint

test-app: ## App: tests
	./kotlin test

app-format: ## App: fix the formatting
	./kotlin do ktlintFormat

integration-check: lint-integration test-integration ## Integration: format, lint and tests with coverage

lint-integration: ## Integration: format and lint
	$(UV_RUN) ruff format --check $(PY_PATHS)
	$(UV_RUN) ruff check $(PY_PATHS)

test-integration: ## Integration: tests, failing below 90% coverage
	$(UV_RUN) pytest

integration-format: ## Integration: fix the formatting and what can be fixed by itself
	$(UV_RUN) ruff format $(PY_PATHS)
	$(UV_RUN) ruff check --fix $(PY_PATHS)

lint-markdown: ## Lint the Markdown files (needs Docker)
	@$(call in_container,/w,--workdir /w $(MARKDOWNLINT_IMAGE) "**/*.md")

lint-typos: ## Look for typos in every file
	$(UV_RUN) typos

lint-shell: ## shellcheck every shell script, found by its shebang
	git grep -lzIE '^#!.*/(env )?(sh|bash|dash|ksh)( |$$)' | xargs -0r $(UV_RUN) shellcheck

lint-workflows: ## Lint the GitHub Actions workflows with actionlint
	actionlint

hassfest: ## Integration: Home Assistant's own checks of its manifest and files (needs Docker)
	@$(call in_container,/github/workspace,$(HASSFEST_IMAGE))
