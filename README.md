# Voice Chat for openHAB

An unofficial, community **voice and chat client for [openHAB](https://www.openhab.org) 5.x**.
Talk to your smart home: speak or type a question, openHAB (HABot or an LLM-based
Human Language Interpreter such as the ChatGPT binding) answers – as text and read aloud.

> This is an independent community project and is **not** affiliated with or endorsed
> by the openHAB Foundation e.V. "openHAB" is a trademark of the openHAB Foundation.

## Screenshots

| Chat | Answer | Settings |
| --- | --- | --- |
| ![Chat](docs/screenshots/screen_inital.png) | ![Answer](docs/screenshots/screen_temperature.png) | ![Settings](docs/screenshots/screen_settings.png) |

## Features

- **Voice input** via the Android SpeechRecognizer (press-to-talk, partial results shown live)
  - On devices **without a speech service** (e.g. Amazon FireOS tablets), an **offline
    recognition engine ([Vosk](https://alphacephei.com/vosk/))** is used automatically
    (setting *Speech recognition engine: Automatic*). The first use downloads the
    small model for the configured language once (~40–50 MB); afterwards recognition
    runs completely on-device. Force the system or offline engine in the settings if needed.
- **Text-to-speech** for answers (can be toggled in the top bar)
- **Multiple chat modes**:
  - *openHAB 5 Chat* – the Main-UI assistant (`POST /rest/voice/interpreters`), with
    server-side conversation history per conversation ID (including clearing it)
  - *HABot Chat* – `POST /rest/habot/chat`
  - *Voice Interpreter* – `POST /rest/voice/interpret` (executes commands)
  - *Custom endpoint* – POST `{"message": …}` to any path, answer is read from
    `answer`/`text`/`message`/`response`/`result`
- **Markdown rendering** of answers (GFM subset: bold, italics, lists, tables, code)
- **Charts**: when the LLM answers a chart request with an inline chart image
  (`<img src="/chart?items=…&period=…">`, see [Charts in chat answers](#charts-in-chat-answers)),
  the app shows it as an image bubble – tap to open a full-screen viewer (pinch zoom).
  The image tag is stripped from the spoken text.
- **Executed commands**: when the interpreter runs tools without a verbal answer, the app
  lists the executed commands (item label → value) from the openHAB 5 conversation history
- **Authentication**: openHAB API token (Bearer / `X-OpenHAB-Token`) or Basic Auth
- **Home-screen widget** (1x1): tap to start speech recognition immediately
- Works against your local openHAB (HTTP and HTTPS) or an openHAB Cloud instance

## Requirements

- Android 8.0+ (API 26)
- An openHAB 5.x server. For the chat experience install the **HABot** add-on and/or an
  LLM-based Human Language Interpreter (e.g. the ChatGPT binding with an OpenRouter/OpenAI key).

### Charts in chat answers

The app renders charts that the LLM embeds in its answer as an HTML image tag pointing to
the openHAB chart servlet. This works out of the box in the **openHAB Main-UI chat** (it
renders answers as HTML) and in this app, but the LLM has to know the convention – add a
rule like the following to your interpreter's system prompt (openHAB 5.3: the
`systemPrompt` parameter of the Voice service; on older setups the ChatGPT binding's
`systemMessage`):

> Chart requests (history, curve, "how did X develop"): answer with one short sentence and
> append exactly this HTML image at the end: `<img src="/chart?items=ITEMNAME&period=PERIOD">`.
> ITEMNAME must be a real, exact item name – resolve it via the `item-find` tool first or
> copy it from a tool result / the device list; never invent item names (a made-up name
> like `Wohnzimmer_Temperatur` yields "Item not found" and no chart). Multiple items may
> be comma-separated (`items=A,B`). PERIOD: `h` = last hour, `D` = last day, `W` = last
> week, `M` = last month, `Y` = last year. The image is rendered by the chat and is not
> read aloud.

Notes:

- The chart itself is rendered server-side by the classic chart servlet from your
  persistence data (e.g. rrd4j) – no extra add-on is needed.
- The app requests a larger PNG itself (`&w=1000&h=500` is appended unless the URL already
  carries size parameters) and strips the tag from the displayed and spoken text.
- Use the HTML tag, not Markdown (`![…](…)`): the openHAB Main-UI chat renders answers
  via `v-html` without Markdown conversion.

Everything else (normal question/answer chat, Markdown answers, spoken answers, executed
command lists, conversation history) works **without** any prompt customization – the app
only needs a chat-capable Human Language Interpreter configured as default interpreter
(openHAB 5.3: Voice settings → Default Human Language Interpreter).

### Device compatibility

- **Fire tablets (FireOS)**: work fully. FireOS ships without a speech recognition
  service, so the app automatically uses the built-in offline recognition (Vosk).
  The language model (~40–50 MB) is downloaded once on first use.
- **Fire TV (Stick/Cube)**: **not supported for voice input** – these devices have no
  microphone available to third-party apps, so speech recognition cannot work there.
  You can still use the app with the on-screen keyboard.

## Building

```bash
./gradlew assembleDebug      # debug APK: app/build/outputs/apk/debug/
./gradlew testDebugUnitTest  # JVM unit tests (JUnit, MockWebServer, Robolectric)
```

Requirements: JDK 17+ (JDK 21 works too) and an Android SDK. `local.properties` with
`sdk.dir=…` is created by Android Studio automatically, or set `ANDROID_HOME`.

## Architecture notes

- The core logic (`ChatViewModel`, `OpenHabClient`, `SettingsStore`, `TextUtil`) is covered
  by JVM unit tests; Android services (TTS/STT wrappers, UI) are intentionally not unit-tested.
- Dependency injection is done via optional constructor parameters in `ChatViewModel`
  (interfaces: `OpenHabApi`, `SettingsStore`, `TtsEngine`, `SpeechEngine`, `ChatStrings`).
- User-facing strings live in `app/src/main/res/values/strings.xml` (English default) with a
  German translation in `values-de`. A `tools/dummy_server.py` simulates an openHAB server
  for manual testing (port 8080).

## Roadmap

- [ ] Release signing + reproducible release builds
- [ ] GitHub Actions CI
- [ ] F-Droid distribution (via IzzyOnDroid, later official F-Droid)
- [ ] More translations

## License

[EPL-2.0](LICENSE) – same license family as the openHAB project itself.
