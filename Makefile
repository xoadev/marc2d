# xoa-base at the one commit the workflows call, so Dependabot moves both together.
XOA_BASE := $(sort $(shell sed -n 's|.*xoadev/xoa-base/\.github/[^@]*@\([0-9a-f]\{40\}\).*|\1|p' .github/workflows/*.y*ml))
$(if $(XOA_BASE),,$(error no workflow calls xoa-base yet: add the one its README shows first))
$(if $(filter 1,$(words $(XOA_BASE))),,$(error the workflows call xoa-base at $(XOA_BASE): one commit, in every uses: line))
include .xoa-base/$(XOA_BASE)/base.mk
include .xoa-base/$(XOA_BASE)/lint/markdown.mk
include .xoa-base/$(XOA_BASE)/lint/python.mk
include .xoa-base/$(XOA_BASE)/lint/shell.mk
include .xoa-base/$(XOA_BASE)/lint/actions.mk
include .xoa-base/$(XOA_BASE)/lint/acaixa.mk
include .xoa-base/$(XOA_BASE)/lint/editorconfig.mk
include .xoa-base/$(XOA_BASE)/lint/typos.mk
.xoa-base/$(XOA_BASE)/%: .xoa-base/$(XOA_BASE)/.fetched ;
.xoa-base/$(XOA_BASE)/.fetched:
	@rm -rf .xoa-base && git init -q $(@D)
	@git -C $(@D) fetch -q --depth 1 https://github.com/xoadev/xoa-base $(XOA_BASE)
	@git -C $(@D) checkout -q FETCH_HEAD && touch $@

.PHONY: check lint test format build files-lint app-check app-lint app-test app-format app-release-check \
	release-apk production-secrets secrets-lint integration-check integration-lint integration-test integration-format hassfest

check: lint test build app-release-check hassfest ## Everything CI runs

lint: app-lint integration-lint files-lint ## Every linter

test: app-test integration-test ## Every test: the app's and the integration's, with coverage

format: app-format integration-format md-format shell-format ## Fix the formatting of everything

files-lint: md-lint shell-lint actions-lint acaixa-lint editorconfig-lint typos-lint secrets-lint ## Markdown, shell, workflows, acaixa runners, .editorconfig, typos, encrypted secrets

# The repository is public: a value sops did not write would publish the key that signs every panel's updates.
secrets-lint: ## Every value in secrets/ is encrypted by sops
	@failed=0; for file in secrets/*.sops.env; do \
	  plain=$$(grep -vE '^(#|$$|sops_)' "$$file" | grep -vE '^[A-Za-z_][A-Za-z0-9_]*=ENC\[AES256_GCM,' || true); \
	  if [ -n "$$plain" ]; then echo "$$file has values sops did not encrypt: $$(echo "$$plain" | cut -d= -f1 | tr '\n' ' ')"; failed=1; fi; \
	  grep -q '^sops_mac=' "$$file" || { echo "$$file has no sops_mac: encrypt it with sops (.sops.yaml)"; failed=1; }; \
	done; exit $$failed

production-secrets: ## Upload secrets/signing.sops.env to the production environment, where the release reads it; needs sops and gh
	sops exec-env secrets/signing.sops.env 'for name in SIGNING_KEYSTORE SIGNING_STORE_PASSWORD SIGNING_KEY_ALIAS SIGNING_KEY_PASSWORD; do \
	  printenv "$$name" | gh secret set "$$name" --env production -R xoadev/marc2d || exit 1; done'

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

# The signing secrets, one file each, the keystore in base64. acaixa delivers them to /run/acaixa/secrets on the prod
# profile's runners, named for marc2d; the GitHub environment's, passed as SECRETS, keep their SIGNING_* names until
# that path is removed. The version code only has to grow, as the run number does; it starts above 1, what debug builds
# use.
# `override`: xoa-base passes SECRETS on the command line, empty without an environment, and a plain assignment cannot
# replace a command-line value.
ifdef SECRETS
SIGNING_FILES := SIGNING_KEYSTORE SIGNING_STORE_PASSWORD SIGNING_KEY_ALIAS SIGNING_KEY_PASSWORD
else
override SECRETS := /run/acaixa/secrets
SIGNING_FILES := marc2d-signing-keystore marc2d-signing-store-password marc2d-signing-key-alias marc2d-signing-key-password
endif
signing_file = $(SECRETS)/$(word $(1),$(SIGNING_FILES))

release-apk: ## Build the signed APK into release/: needs VERSION and BUILD_NUMBER, and the signing secrets in SECRETS
	@test -n "$(VERSION)" -a -n "$(BUILD_NUMBER)" -a -d "$(SECRETS)" \
		|| { echo "VERSION, BUILD_NUMBER and the folder with the signing secrets are needed (SECRETS, $(SECRETS) by default)" >&2; exit 1; }
	mkdir -p build release
	cp app/module.yaml build/module.yaml.keep
	trap 'cp build/module.yaml.keep app/module.yaml; rm -f build/marc2d.jks app/keystore.properties' EXIT; \
	base64 -d "$(call signing_file,1)" > build/marc2d.jks; \
	printf 'storeFile=%s\nstorePassword=%s\nkeyAlias=%s\nkeyPassword=%s\n' "$(CURDIR)/build/marc2d.jks" \
		"$$(cat "$(call signing_file,2)")" "$$(cat "$(call signing_file,3)")" \
		"$$(cat "$(call signing_file,4)")" > app/keystore.properties; \
	code=$$((100 + $(BUILD_NUMBER))); \
	sed -i "s/^    versionName: .*/    versionName: $(VERSION)\n    versionCode: $$code\n    signing:\n      enabled: true/" \
		app/module.yaml; \
	./kotlin build -m app -v release
	cp $(RELEASE_DIR)/gradle-project-release.apk release/marc2d.apk
	cd release && sha256sum marc2d.apk > marc2d.apk.sha256

integration-check: integration-lint integration-test hassfest ## Integration: ruff, tests with coverage and hassfest

integration-lint: python-lint ## Integration: ruff's rules and layout

integration-test: ## Integration: tests, failing below 90% coverage
	uv run --frozen pytest

integration-format: python-format ## Integration: fix the formatting and what can be fixed by itself

# Dependabot does not read Makefiles: bump it by hand, to the digest Home Assistant's hassfest action runs.
HASSFEST_IMAGE := ghcr.io/home-assistant/hassfest@sha256:d39db55bc81232a76e262bfbbcd5779f9f5d96b8f9414b17f073cbc5f970ee07
# acaixa's Docker sees none of the job's folders: a mount would be empty and pass, so the files are copied in. The
# proxy is the job's only way out.
hassfest: ## Integration: Home Assistant's own checks of its manifest and files (needs Docker)
	@id=$$(docker create -e HTTP_PROXY -e HTTPS_PROXY -e NO_PROXY $(HASSFEST_IMAGE)) && \
	trap 'docker container rm --force "$$id" >/dev/null' EXIT && \
	git ls-files -z --cached --others --exclude-standard | \
		tar -c --null -T - --ignore-failed-read --transform 's,^,github/workspace/,' | docker cp - "$$id:/" && \
	docker start --attach "$$id"
