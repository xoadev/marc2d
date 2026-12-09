# xoadev/xoa-base at the commit the project's workflows call, which Dependabot moves: make reads it
# from them, fetches it into .xoa-base/ when it is missing or at another commit, and git checks it.
XOA_BASE := $(sort $(shell sed -n 's|.*xoadev/xoa-base/\.github/[^@]*@\([0-9a-f]\{40\}\).*|\1|p' .github/workflows/*.y*ml))
$(if $(XOA_BASE),,$(error no workflow calls xoa-base yet: add the one its README shows first))
$(if $(filter 1,$(words $(XOA_BASE))),,$(error the workflows call xoa-base at $(XOA_BASE): one commit, in every uses: line))
include .xoa-base/$(XOA_BASE)/base.mk
include .xoa-base/$(XOA_BASE)/lint/markdown.mk
include .xoa-base/$(XOA_BASE)/lint/python.mk
include .xoa-base/$(XOA_BASE)/lint/shell.mk
include .xoa-base/$(XOA_BASE)/lint/actions.mk
include .xoa-base/$(XOA_BASE)/lint/editorconfig.mk
.xoa-base/$(XOA_BASE)/%: .xoa-base/$(XOA_BASE)/.fetched ;
.xoa-base/$(XOA_BASE)/.fetched:
	@rm -rf .xoa-base && git init -q $(@D)
	@git -C $(@D) fetch -q --depth 1 https://github.com/xoadev/xoa-base $(XOA_BASE)
	@git -C $(@D) checkout -q FETCH_HEAD && touch $@

# Two parts, each with its own check, which CI runs on the runner it needs: app, the Android app, and integration,
# the Home Assistant integration. The repository's own lint (Markdown, shell, workflows, .editorconfig, typos) is
# files-lint.
.PHONY: check lint test format build files-lint typos-lint app-check app-lint app-test app-format app-release-check \
	release-apk integration-check integration-lint integration-test integration-format hassfest

check: lint test build app-release-check hassfest ## Everything CI runs

lint: app-lint integration-lint files-lint ## Every linter

test: app-test integration-test ## Every test: the app's and the integration's, with coverage

format: app-format integration-format md-format shell-format ## Fix the formatting of everything

files-lint: md-lint shell-lint actions-lint editorconfig-lint typos-lint ## Markdown, shell, workflows, .editorconfig, typos

typos-lint: ## typos over every file
	$(call xoa-require,typos,1.30.0,https://github.com/crate-ci/typos#install)
	@typos

# ---------------------------------------------------------------------------------------------------------------------
# app: the Android app, built with Kotlin Toolchain (./kotlin), which brings its own JDK and Gradle.

app-check: app-lint app-test build app-release-check ## App: ktlint, Compose rules, tests, the APK and the release's R8

app-lint: ## App: ktlint and Compose rules
	./kotlin check ktlint

app-test: ## App: tests
	./kotlin test

app-format: ## App: fix the formatting
	./kotlin do ktlintFormat

build: ## Build the APK
	./kotlin build -m app

# R8 shrinks and renames the release, and native code finds Java fields by name: v0.1.0 crashed on start because JNA's
# Pointer.peer was renamed. A debug build never shows it, so this builds the release, unsigned, and looks inside.
RELEASE_DIR := build/tasks/_app_buildAndroidRelease
RELEASE_DEX := build/release-dex
app-release-check: ## App: build the release and check R8 kept what native code looks up by name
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

# xoa-base's release.yml calls it at the draft's commit, in the environment production, with VERSION, BUILD_NUMBER and
# SECRETS, a folder with each of the environment's secrets as a file: SIGNING_KEYSTORE (the keystore, in base64),
# SIGNING_STORE_PASSWORD, SIGNING_KEY_ALIAS and SIGNING_KEY_PASSWORD. It leaves in release/ the signed APK and its hash.
# The version code only has to grow, and the run number always does; it starts above 1, what debug builds use.
# module.yaml changes only while building, and the key is in build/ only while it signs.
release-apk: ## Build the signed APK into release/: needs VERSION, BUILD_NUMBER and SECRETS
	@test -n "$(VERSION)" -a -n "$(BUILD_NUMBER)" -a -d "$(SECRETS)" \
		|| { echo "VERSION, BUILD_NUMBER and SECRETS (a folder with the signing secrets) are needed" >&2; exit 1; }
	mkdir -p build release
	cp app/module.yaml build/module.yaml.keep
	trap 'cp build/module.yaml.keep app/module.yaml; rm -f build/marc2d.jks app/keystore.properties' EXIT; \
	base64 -d "$(SECRETS)/SIGNING_KEYSTORE" > build/marc2d.jks; \
	printf 'storeFile=%s\nstorePassword=%s\nkeyAlias=%s\nkeyPassword=%s\n' "$(CURDIR)/build/marc2d.jks" \
		"$$(cat "$(SECRETS)/SIGNING_STORE_PASSWORD")" "$$(cat "$(SECRETS)/SIGNING_KEY_ALIAS")" \
		"$$(cat "$(SECRETS)/SIGNING_KEY_PASSWORD")" > app/keystore.properties; \
	code=$$((100 + $(BUILD_NUMBER))); \
	sed -i "s/^    versionName: .*/    versionName: $(VERSION)\n    versionCode: $$code\n    signing:\n      enabled: true/" \
		app/module.yaml; \
	./kotlin build -m app -v release
	cp $(RELEASE_DIR)/gradle-project-release.apk release/marc2d.apk
	cd release && sha256sum marc2d.apk > marc2d.apk.sha256

# ---------------------------------------------------------------------------------------------------------------------
# integration: the Home Assistant integration, its tests' Python packages pinned in uv.lock (--frozen fails instead of
# changing it); uv, Python and ruff come with the machine.

integration-check: integration-lint integration-test hassfest ## Integration: ruff, tests with coverage and hassfest

integration-lint: python-lint ## Integration: ruff's rules and layout

integration-test: ## Integration: tests, failing below 90% coverage
	uv run --frozen pytest

integration-format: python-format ## Integration: fix the formatting and what can be fixed by itself

# Dependabot does not read Makefiles: bump it by hand. The hassfest Home Assistant's action ran on 2026-12-07.
HASSFEST_IMAGE := ghcr.io/home-assistant/hassfest@sha256:d39db55bc81232a76e262bfbbcd5779f9f5d96b8f9414b17f073cbc5f970ee07
# On acaixa's runners the job's Docker is a container apart, which sees none of the job's folders: a mounted folder
# would be an empty one, and its check would pass. So the container gets the repository's files copied in; the proxy
# goes in too, the job's only way out there.
hassfest: ## Integration: Home Assistant's own checks of its manifest and files (needs Docker)
	@id=$$(docker create -e HTTP_PROXY -e HTTPS_PROXY -e NO_PROXY $(HASSFEST_IMAGE)) && \
	trap 'docker container rm --force "$$id" >/dev/null' EXIT && \
	git ls-files -z --cached --others --exclude-standard | \
		tar -c --null -T - --ignore-failed-read --transform 's,^,github/workspace/,' | docker cp - "$$id:/" && \
	docker start --attach "$$id"
