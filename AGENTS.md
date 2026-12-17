# marc2d

marc2d is an Android app that turns a phone fixed to the wall into the console of the house. It
connects to Home Assistant and the intercoms, and exposes their functions. It is not the control
hub: anything that is house logic belongs in Home Assistant. This file is the working contract for
any agent and for people: XOA's shared rules, which the `xoa` plugin of xoa-agents installs in
`.claude/rules/xoa/` (`XOA_RULES` in `.claude/settings.json`), and what follows, which is marc2d's
own. `CLAUDE.md` points here.

marc2d is a project on the obradoiro: its agent takes the role of xoa-obradoiro's `agents/project`,
which brings everything XOA shares. This file says only what is marc2d's.

## Documents

- `SPEC.md` is the source of truth for scope, delivery order and decisions. If a change contradicts
  it, update it in the same commit.
- `DESIGN.md` is the style of the app and the droid: everything visual follows it.
- `README.md` has the architecture diagram: update it if the pieces or their connections change.

## Repository map

| Path                        | What it is                                          |
| --------------------------- | --------------------------------------------------- |
| `app/`                      | the Android app, in Kotlin and Compose              |
| `custom_components/marc2d/` | the Home Assistant integration, installed with HACS |
| `tests/`                    | the integration's tests                             |
| `plugins/ktlint/`           | our ktlint plugin for Kotlin Toolchain              |

## Work cycle

Spec, change, checks, commit, PR. Nothing is finished until the checks of what you touched are
green, and CI runs them all. Everything reaches `main` through a PR, from its own branch.

`make help` lists the targets: `make check` is everything CI runs, and each part, `app` and
`integration`, has its own (`make app-check`). What every XOA Makefile shares, the linters
included, comes from xoa-base, at the commit the workflows call.

The Makefile only wraps `./kotlin`, `uv`, the linters and Docker. The build uses Kotlin Toolchain:
do not add Gradle. uv, Python and the linters (ruff, rumdl, typos, shellcheck, shfmt, actionlint,
zizmor, editorconfig-checker) come with the machine, acaixa's catalog on CI, and nothing in the
repository pins them; a target says which one is missing. The tests' Python packages are
pinned in `pyproject.toml` and `uv.lock`: after changing them, run `uv lock`. The integration's
tests fail below 90% coverage. CI also runs hassfest and the HACS validation.

## App and integration

They change together: the app has no users to keep compatible, so a protocol change goes in one PR,
with a test on each side. What the panel does is decided in Home Assistant: a new option goes in the
integration's form, and whenever possible turning it off just leaves it out of the configuration,
instead of adding logic to the app. Secrets reach a panel only through `marc2d/config/subscribe`,
which checks its user.

## Open project

The repo is for anyone: nothing from a specific install, such as IPs, real entities or panel names.
Examples use documentation addresses (`192.0.2.x`). Each home's configuration lives in its own
repo.

## Conventions

- **Kotlin:** tabs, trailing commas and 160 columns at most; the details are in `.editorconfig`.
- **Package:** all code lives under `dev.xoa.marc2d`.
- **Commits:** Conventional Commits (`feat:`, `fix:`, `docs:`, `chore:`).
- **ktlint plugin:** test a change in `plugins/ktlint` with a file that breaks the rules: it has to
  fail.
- **No backward compatibility:** the project has no users, so break whatever needs breaking.

## The agent

The agent on the obradoiro works on issues labelled `agent` by the mestre or Javi
(`.github/workflows/agent.yml`). It works on the integration, the documents and the lints:
`make integration-lint integration-test files-lint`. Its runner has no JDK, no Android SDK and no
Docker (`[profiles.agent]` in `.acaixa/runners.toml`), so it does not build or test the app, nor run
hassfest. A change to `app/` is left to CI, and the pull request says so. It reaches no device: a
panel gets a change through a release, which Home Assistant installs.

## Libraries

- All versions go in `libs.versions.toml`, and a library is added when it is first used.
  The exception is ktlint and its rules, which are in `plugins/ktlint/plugin.yaml`.
- Nothing can depend on Google services: the panels run LineageOS without them.
- XOA's own (`xoadev/xoa-base`) takes its latest release at once: the week's wait is for everyone
  else's.
- A new library is justified in `SPEC.md`, under Decisions. If the Android API is enough, do not add
  it.

## Secrets

Tokens, passwords and the addresses of other installs are kept in the app's private storage, never
in the repo, logs or tests. Android backups are disabled for this reason: do not re-enable them.

The one exception is the release's signing keystore and its passwords, in
`secrets/signing.sops.env`, encrypted with SOPS for Javi's key (`.sops.yaml`). `make secrets-lint`
fails on a value sops did not write, and `make production-secrets` uploads them to the `production`
environment, where the release reads them. A new keystore means every installed panel has to be
reinstalled by hand: Android does not take an update signed with another key.

## Tests

Test against real behavior: the integration's tests run a real Home Assistant, so do not mock its
flows. Never put real addresses or secrets in tests.

## Testing with real devices

- Always use `adb` with `-s <serial>`: other phones may be connected, including personal ones. Check
  the model before installing anything.
- In kiosk mode, `am force-stop` does not close the app. On a debug build, restart it with
  `run-as dev.xoa.marc2d kill <pid>`. A release build is not debuggable, so `run-as` fails: reboot
  the phone (`adb reboot`).
- Tests against an intercom are done from the direct LAN. Over the Tailscale subnet route the
  traffic leaves with SNAT and the result is not valid.
- The verified VTO details are in `SPEC.md`: do not change them without checking again against the
  device.
- Sounding the siren, speaking through the speakers or calling Home Assistant services affects a
  house with people inside: ask for permission first.
