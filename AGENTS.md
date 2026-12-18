# marc2d

marc2d is an Android app that turns a phone fixed to the wall into the console of the house. It
connects to Home Assistant and the intercoms, and exposes their functions. It is not the control
hub: anything that is house logic belongs in Home Assistant.

marc2d is a project on the obradoiro: what XOA shares comes from it, through the `xoa` plugin's
rules (`.claude/rules/xoa/`) and the role of its project agent (xoa-obradoiro's `agents/project`).
This file says only what is marc2d's. `CLAUDE.md` points here.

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

## Checks

`make help` lists the targets: `make check` is everything CI runs, and each part, `app` and
`integration`, has its own (`make app-check`, `make integration-check`). The build uses Kotlin
Toolchain (`./kotlin`): do not add Gradle. The tests' Python packages are pinned in `pyproject.toml`
and `uv.lock`: after changing them, run `uv lock`. The integration's tests fail below 90% coverage.
CI also runs hassfest and the HACS validation.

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
- **ktlint plugin:** test a change in `plugins/ktlint` with a file that breaks the rules: it has to
  fail.
- **No backward compatibility:** the project has no users, so break whatever needs breaking.

## The agent

Its checks are `make integration-lint integration-test files-lint`. Its runner (`[profiles.agent]`
in `.acaixa/runners.toml`) has no JDK, no Android SDK and no Docker, so the app's build and tests
and hassfest are left to CI. It reaches no panel: a change gets there through a release, which Home
Assistant installs.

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
`secrets/signing.sops.env`, encrypted with SOPS for the developer's key (`.sops.yaml`).
`make secrets-lint` fails on a value sops did not write. The release reads the signing from acaixa's
secrets (`[profiles.sign]` in `.acaixa/runners.toml`, delivered to `/run/acaixa/secrets`), not from
the file above; `make production-secrets` uploads them to the `production` environment, which is
being retired. A new keystore means every installed panel has to be reinstalled by hand: Android
does not take an update signed with another key.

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
