# marc2d

[![ci](https://github.com/xoadev/marc2d/actions/workflows/ci.yml/badge.svg)](https://github.com/xoadev/marc2d/actions/workflows/ci.yml)

**M**óvil **A**ndroid **R**eciclado **C**omo **C**onsola **D**omótica: MAR + C² + D. In English, a
recycled Android phone turned into a home console.

marc2d turns an old phone, fixed to the wall, into your home's console: clock and widgets, video
intercom, cameras, siren and sensors, connected to [Home Assistant](https://www.home-assistant.io/).
The logic stays in Home Assistant: the panel is not the hub.

It's a half-joking personal project, shared in case it's useful to someone.

## What it does

On the wall:

- **Clock and widgets** on a black screen, designed for OLED panels that stay on all day. Widgets
  are Home Assistant templates: the weather, the cheap hours of electricity, the car's battery or
  anything else, opening their detail when tapped.
- **Photos** as a screensaver, from any Home Assistant media source, such as a folder or an Immich
  album, when nobody touches the panel.
- **Cameras** from Home Assistant in full screen, swiping from one to the next. Another panel's
  camera plays from its own stream, and **Talk** calls that panel, like a door station.
- **A droid**, 16×16 pixels, that wanders around the screen and shows what's going on with the color
  of its eye: an alarm, the camera recording, listening, offline or asleep.

At the door:

- **Intercom:** it rings, you answer with audio and video, and you can call it yourself, over SIP
  or, for intercoms with an RTSP backchannel, over RTSP from the moment it rings. Answering on one
  panel, or in the intercom's own app, stops the others ringing. Tested with a Dahua VTO2202F.
- **Phone calls**, if the phone has a SIM: they ring and you answer on the same call screen, on the
  speaker. It calls the contacts you list in Home Assistant, from its menu or from an automation,
  and names their calls.

On your own phone:

- **Buttons for the house**, such as opening the gate, with your fingerprint and the state the
  door's sensor sees. You define them once in Home Assistant and choose which ones each phone shows.
  The integration is ready for any app that speaks its [protocol](SPEC.md#phones); this repository
  has none.

For Home Assistant:

- **Sensors:** light, presence guessed from the light, battery, temperature, charging and Wi-Fi.
- **A siren** on the alarm channel and **a speaker** for `tts.speak` and any other audio.
- **Its own camera**, off by default: an RTSP stream for Home Assistant or Frigate, on only while
  someone watches and always shown on screen.
- **Voice commands**, off by default: it listens for a wake phrase, configurable, on the device and
  sends what follows to Assist.
- **Screen brightness and the droid's state**, set from Home Assistant.
- **A hunt:** `marc2d.hunt` makes the panel take a picture of the first face or person it sees, for
  an automation to hand to an LLM. The person detector runs on the phone.

Running it:

- **A kiosk:** the app is the home screen and the device owner, starts by itself and reconnects by
  itself.
- **Set up from Home Assistant:** the panel joins by scanning a QR code, and everything else is in
  the integration's options.
- **Updates** from Home Assistant, installed by the panel itself.

How each one behaves is in [SPEC.md](SPEC.md).

## Status

In testing, with a single panel. Releases are published by hand from `main`. Things still break
freely.

## What you need

- A phone with Android 15 or later. It's used with LineageOS and without Google services.
- Home Assistant.
- For the intercom, a device that works as a SIP server on your home network.

## Architecture

```mermaid
flowchart LR
    subgraph home["Home network"]
        subgraph panel["Panel: Pixel powered by PoE"]
            ui["Compose UI<br/>time, widgets, call"]
            svc["Foreground service"]
            sip["Linphone SDK"]
            hac["HA client<br/>Ktor"]
            rtsp["RTSP server<br/>optional"]
            voice["Vosk<br/>wake phrase"]
            sys["Android<br/>audio, screen, camera"]
            tel["Android Telecom<br/>SIM calls"]
        end
        vto["Dahua VTO intercoms<br/>SIP server"]
        ha["Home Assistant"]
        frigate["Frigate or similar"]
    end

    ui <--> svc
    svc --> sip
    svc --> hac
    svc --> rtsp
    svc --> voice
    svc --> sys
    tel -- "InCallService<br/>phone calls" --> ui
    rtsp --> sys
    sip <-- "SIP and RTP<br/>registration, call, audio and video" --> vto
    svc <-- "RTSP, optional<br/>video and sound; the panel's voice" --> vto
    hac <-- "WebSocket<br/>configuration, entities, doorbell, widgets, Assist" --> ha
    ui -- "HTTP(S)<br/>photos, signed" --> ha
    ha -- "RTSP" --> rtsp
    frigate -- "RTSP" --> rtsp
    ha -- "HTTPS<br/>latest version" --> github["GitHub releases"]
    svc -- "HTTPS<br/>signed APK" --> github
```

| Connection  | Who starts it | What for                                                   |
| ----------- | ------------- | ---------------------------------------------------------- |
| SIP and RTP | both          | the panel registers; the intercom calls; audio and video   |
| WebSocket   | the panel     | configuration, entities, doorbell, widgets, photos, Assist |
| RTSP        | HA or Frigate | reading the video; the camera is only on during it         |
| RTSP        | the panel     | the intercom's video and sound, and its voice, if set      |
| HTTPS       | HA, the panel | HA looks for new versions; the panel downloads the APK     |
| HTTP(S)     | the panel     | the screensaver's photos, from HA with a signed address    |

The intercom only works from the home network: over Tailscale, the subnet router's SNAT prevents the
intercom from reaching the panel.

## Stack

Kotlin and Jetpack Compose on Kotlin Toolchain, Linphone SDK, Ktor Client, kotlinx.serialization,
DataStore, Vosk, CameraX and ZXing, with our own small RTSP server for the camera. The reasons are
in
[SPEC.md](SPEC.md#decisions).

## Development

Everything runs through `make`, and the `./kotlin` script it uses downloads the app's toolchain.

`make help` lists the targets; `make check` is what CI runs. The linters come with the machine:
a target says which one is missing.

```sh
adb -s <serial> install -r build/tasks/_app_buildAndroidDebug/gradle-project-debug.apk
```

CI also runs hassfest, the HACS validation and actionlint. The working rules are in
[AGENTS.md](AGENTS.md).

## Setting up a panel

1. In Home Assistant, install the integration: in HACS, add this repository as a custom repository
   of type Integration.

2. Install the APK on a phone with no screen lock or accounts, and enable kiosk mode on it:

   ```sh
   adb -s <serial> shell dpm set-device-owner dev.xoa.marc2d/.PanelAdminReceiver
   ```

3. On LineageOS with restricted networking enabled, new apps have no network. Go to Settings, Apps,
   marc2d, **Wi-Fi data usage** and enable **Allow network access**. Otherwise the app fails with
   `UnknownHostException` or `SocketTimeoutException` even though the phone can reach Home
   Assistant.

4. In Home Assistant, add the marc2d integration, name the panel, scan its QR code from the app and
   set the panel up in the integration's options.

While the app is the device owner, Android will not let you uninstall it. To undo this: tap the
clock, open **Settings** and choose **Exit kiosk mode**.

To reinstall the app on a panel, for example after a new signing key: leave the kiosk, uninstall it,
install the new APK and make it the device owner again. Then, in Home Assistant, choose
**Reconfigure** on the panel and scan the new code: it keeps its options and entities.

## A hunt for the door

When the entrance door opens, the panel looks for a person for up to two minutes, and the first
picture goes to an LLM. Replace the entities with your own:

```yaml
triggers:
  - trigger: state
    entity_id: binary_sensor.entrance_door
    to: "on"
actions:
  - action: marc2d.hunt
    data:
      config_entry_id: YOUR_PANEL_ENTRY_ID
      target: person
      timeout: 120
  - wait_for_trigger:
      - trigger: event
        event_type: marc2d_hunt
        event_data:
          result: found
    timeout: 130
    continue_on_timeout: false
  - action: ai_task.generate_data
    data:
      task_name: Who is at the door
      instructions: Describe the person in the picture in one sentence.
      attachments:
        - media_content_id: media-source://image/{{ wait.trigger.event.data.entity_id }}
          media_content_type: image/jpeg
    response_variable: answer
```

`target: face` uses the camera's own face detection instead, which needs the face in view. The
picture stays in the panel's **Hunt** image until the next one, and `marc2d_hunt` also says when a
hunt found nothing (`timeout`) or could not look (`failed`).

## License

[GPLv3](LICENSE).
