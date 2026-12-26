# BC-airpods — AirPods on Galaxy and other Android phones · BC v1.0.0

[![Release](https://img.shields.io/github/v/release/bucho0110/BC-airpods)](https://github.com/bucho0110/BC-airpods/releases/latest)
[![Android 10+](https://img.shields.io/badge/Android-10%2B-3DDC84)](#features-by-android-version)
[![Root not required](https://img.shields.io/badge/root-not%20required-1F6FEB)](#features-by-android-version)
[![License: BUCHO Free-of-Charge Public License](https://img.shields.io/badge/license-BUCHO%20Free--of--Charge-lightgrey)](LICENSE)

**English** | [한국어](README.ko.md)

BC-airpods is a free app for people who use AirPods with a Samsung Galaxy or another Android phone.
It shows the battery level of each earbud and the charging case in the app and on a home screen widget, and it lets you control music or launch an AI assistant by pressing the AirPods stem.
Root access is not required, and the app does not request the Internet permission.

| App | Widget (dark and white) | Widget settings |
|:---:|:---:|:---:|
| <img src="docs/images/app.png" width="250" alt="Main screen with battery level and noise control"> | <img src="docs/images/widget.png" width="250" alt="Home screen widget on dark and white backgrounds"> | <img src="docs/images/widget-settings.png" width="250" alt="Widget background and transparency settings"> |

**[Download the latest version (APK)](https://github.com/bucho0110/BC-airpods/releases/latest/download/BC-airpods.apk)**

> If this app is useful to you, please consider giving the repository a **Star**. It helps other AirPods users find it.

**Contents** — [Features by Android version](#features-by-android-version) · [Installation](#installation) · [Usage](#usage) · [Known limitations](#known-limitations) · [Troubleshooting](#troubleshooting) · [Permissions and privacy](#permissions-and-privacy) · [Building from source](#building-from-source) · [License](#license)

## Features by Android version

| Feature | Android 17 or later | Android 10 to 16 |
|---|:---:|:---:|
| Pressing once, twice, or three times, including during playback | Yes | Yes |
| Launching an AI assistant that listens through the AirPods microphone, even when the screen is off | Yes | Yes |
| Battery level (left, right, case) in 1% steps, charging status, and in-ear status | Yes | No¹ |
| Pausing when an earbud is removed and resuming when it is put back in | Yes | No |
| Switching the noise control mode (supported AirPods models) | Yes | No |
| Home screen widget | Yes | Can be added, but shows no battery values¹ |

¹ AirPods with recent firmware encrypt the battery level in their public Bluetooth signal.
The values can then be read only through Apple's dedicated channel, which is available without root access on Android 17 or later.

Galaxy phones run Android 17 from One UI 9 onward.
Operation has been verified on a Galaxy S25 Ultra (Android 17) and a Galaxy Note10 (Android 12).

> **Interface language** — The app is currently available in Korean only.
> This document gives each label in Korean, followed by its English meaning.

## Installation

1. Download [BC-airpods.apk](https://github.com/bucho0110/BC-airpods/releases/latest/download/BC-airpods.apk) on the phone and open it.
   If the phone asks whether to allow the installation of unknown apps, allow it for the browser or file manager in use.
   The installed app is listed on the phone as **AirPods Universal Ctrl**.
2. Uninstall or disable other AirPods apps.
   Only one app at a time can use the dedicated channel.
3. Open the app and complete the three required settings.
   The app shows a button for each setting that is still missing.

   | Setting | Purpose |
   |---|---|
   | ① 근처 기기·알림 권한 (Nearby devices and notifications) | Finds the AirPods and shows their status in a notification. |
   | ② 알림 접근 (Notification access) | Plays and pauses music apps. The app does not read the content of notifications. |
   | ③ 다른 앱 위에 표시 (Display over other apps) | Opens the AI assistant while the screen is off. |

4. If Android blocks a setting as restricted in step 3, open Settings → Apps → AirPods Universal Ctrl → ⋮ (top right) → **Allow restricted settings**, and then turn the setting on again.
   The ⋮ menu appears only after the setting has been blocked once.
5. If the phone often stops the app, open **선택 설정 보기 (Show optional settings)** and use **배터리 사용 제한 풀기 (Remove battery restrictions)**.

The app starts automatically after the phone is restarted or the app is updated.

### If the installation is blocked

| Blocked by | Solution |
|---|---|
| Google Play Protect | Play Store → profile icon → **Play Protect** → settings (gear icon) → turn off **Scan apps with Play Protect** → install the app → turn the setting back on. Play Protect may block apps from outside the Play Store that use notification access or accessibility permissions. |
| Samsung Auto Blocker | Settings → Security and privacy → **Auto Blocker** → off → install the app → turn it back on. Updates to this app are also blocked while Auto Blocker is on. |
| Google developer verification | Starting in 2027, Google will expand this requirement to more countries in stages. Where it applies, turn on Settings → Developer options → **Allow apps from unverified developers**. A one-time waiting period of 24 hours applies. Installation from a computer with ADB does not require this step. |

## Usage

### Pressing the stem

| Press | Default action |
|---|---|
| 한 번 누르기 (Press once) | 재생·멈춤 (Play or pause) |
| 두 번 누르기 (Press twice) | AI 부르기 (Launch the AI assistant) |
| 세 번 누르기 (Press three times) | 다음 곡 (Next track) |
| Press and hold | The phone's default assistant. See [Press and hold](#press-and-hold). |

The first three can be changed under **에어팟 버튼 (AirPods button)** in the app.
The available actions are 재생·멈춤 (Play or pause), AI 부르기 (Launch the AI assistant), 다음 곡 (Next track), 이전 곡 (Previous track), 소리 키우기 (Volume up), 소리 줄이기 (Volume down), and 안 함 (No action).

### AI assistant

By default, the app opens **Search Live** in the Google app, which starts listening through the AirPods microphone immediately.
If Search Live is not available, the app uses Google voice search instead.
Under **부르는 방법 (Launch method)**, you can select a different method, including an app of your choice such as Gemini or ChatGPT.
With an app of your choice, you need to start voice input manually in that app.

### Press and hold

The phone handles this action by itself, so keep **길게 누르기도 이 앱이 받기 (Handle press and hold in this app)** turned off.
The first time you press and hold, an app selection dialog appears. Choose **Google** and then **Always**.
If pressing and holding only changes the noise control mode, set that earbud's Press and Hold action to Siri in the AirPods settings on an iPhone, iPad, or Mac.
The setting is stored in the AirPods.

### Home screen widget

- **Adding**: tap **1×1 놓기 (Add 1×1)** or **2×1 놓기 (Add 2×1)** under **홈 화면 위젯 (Home screen widget)** in the app, or select the app in the widget list of the home screen.
- **Resizing**: touch and hold the widget and drag its edge. A square widget shows three rows of numbers, and a wide or tall widget shows three ring gauges.
- **Background and transparency**: touch and hold the widget and tap **Settings**. Select **다크 (Dark)** or **화이트 (White)** and adjust **투명도 (Transparency)**. The same options are available in the app, and changes apply to all widgets.
- **Reading the widget**: L is the left earbud, R is the right earbud, and the box is the charging case. A lightning bolt means charging, orange means 20% or less, and red means 10% or less. Dimmed numbers are the last values received, shown while the AirPods are disconnected or the case lid is closed.

## Known limitations

- A press within about 0.3 seconds after a new track starts is handled by the music app.
- On a phone locked with a PIN, pattern, or password, pressing twice plays a tone, and the AI assistant opens after the phone is unlocked. If the phone is not unlocked within 15 seconds, the request is canceled.
- Presses are not handled by this app during a call, when audio is not routed to the AirPods, or when only non-AirPods earphones are connected.
- Apple has not published the specification of the dedicated channel. A firmware or Android update may block it. Stem presses and the AI assistant work independently of this channel.

## Troubleshooting

| Symptom | Solution |
|---|---|
| The battery level does not appear | Read the message below the battery card. If it says that another app is using the channel, stop or disable that app and tap **전용 채널 다시 연결 (Reconnect dedicated channel)** under **고급 설정 보기 (Show advanced settings)**. |
| Sound problems after the dedicated channel is turned on | Turn off **에어팟 전용 채널 사용 (Use dedicated AirPods channel)** in the advanced settings. Stem presses and the AI assistant continue to work. |
| Pressing twice skips a track | Check the **지금 (Now)** line under **에어팟 버튼 (AirPods button)**. If it does not say **받고 있음 (Receiving)**, fix the issue shown there. |
| The assistant listens through the phone microphone | Check the reason in the **마이크 (Microphone)** line. If sound problems occur, turn off **AI가 에어팟 마이크로 듣기 (AI listens through the AirPods microphone)**. |
| The AirPods are not found | Select them under **내 에어팟 고르기 (Select my AirPods)** in the advanced settings. |
| The widget has no **Settings** button | Some home screen apps do not show it. Use **홈 화면 위젯 (Home screen widget)** in the app. |

For questions and problem reports, use [Issues](https://github.com/bucho0110/BC-airpods/issues).
To include diagnostic information, tap **60초 기록 (Record for 60 seconds)** under **문제 확인 (Diagnostics)**, repeat the action that fails, tap **진단 복사 (Copy diagnostics)**, and paste the text into the issue.
The text contains the phone model and Android version. It does not contain full Bluetooth addresses, serial numbers, or device names.

## Permissions and privacy

| Permission | Reason |
|---|---|
| Nearby devices | Finds the AirPods and receives their battery level and status. |
| Notifications | Shows the battery level and reports problems when launching the AI assistant. |
| Notification access | Android requires it for controlling playback in music apps. The content of notifications is not read. |
| Display over other apps | Opens the AI assistant while the screen is off. |
| Accessibility (optional) | Replaces "Display over other apps" when that setting cannot be turned on. Screen content and input are not read. |
| Location (Android 10 and 11 only) | Android 10 and 11 require it for Bluetooth scanning. |

- The app has no Internet permission and does not transmit data. Settings and the last battery values are stored only on the phone.
- The app has no microphone permission and does not record sound. It only connects the AirPods microphone while the assistant app is listening. Voice input is processed by the selected assistant app.

## Building from source

JDK 17 and Android SDK Platform 34 are required.

```
git clone https://github.com/bucho0110/BC-airpods.git
cd BC-airpods
./gradlew assembleRelease
```

On Windows, use `.\gradlew.bat assembleRelease`.
The output file is `build/outputs/apk/release/BC-airpods-release.apk`.
It is signed with the debug key of the computer used for the build, so you must uninstall the released version before installing this build.

## License

[BUCHO Free-of-Charge Public License](LICENSE) — anyone may use, copy, modify, and distribute this app free of charge.
Selling the app, or distributing or providing it as part of a paid product or paid service, is not permitted.
When distributing the app or a modified version, include the full license text and the attribution notice.
The open-source components included in the app are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

AirPods, iPad, iPhone, Mac, and Siri are trademarks of Apple Inc.
Other product names are trademarks of their respective owners.
BC-airpods is an independent project and is not affiliated with or endorsed by Apple, Samsung, or Google.
